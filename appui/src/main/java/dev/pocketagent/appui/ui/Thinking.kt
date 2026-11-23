package dev.pocketagent.appui.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketagent.appui.R
import dev.pocketagent.appui.glass.rememberReducedMotion
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged

/** What the reasoning ticker shows: the newest finished sentence, or the tail of the first one still being written. */
internal object ThinkText {
    private val enders = charArrayOf('。', '！', '？', '.', '!', '?', '\n', '；', ';')
    private const val TAIL = 48

    fun latest(text: String): String? {
        val s = text.trimEnd()
        if (s.isBlank()) return null
        // The newest sentence that has ended: the span between the last two enders.
        val end = s.lastIndexOfAny(enders)
        if (end > 0) {
            val start = s.lastIndexOfAny(enders, end - 1) + 1
            s.substring(start, end + 1).trim().takeIf { it.length > 1 }?.let { return it }
        }
        // Nothing has ended yet: what is being written now, its last words.
        val open = s.substring(end + 1).trim()
        return if (open.length <= TAIL) open.ifBlank { null } else "…" + open.takeLast(TAIL)
    }

    /** Whole seconds, at least 1: a reply that took 0.4 s did not think for "0 seconds". */
    fun seconds(fromMs: Long, toMs: Long): Int = (((toMs - fromMs).coerceAtLeast(0) + 500) / 1000).toInt().coerceAtLeast(1)
}

/**
 * The model thinking, as one quiet line in the conversation (not a bubble).
 * Live: "Thinking · 3s" with a light passing over the word, and the newest sentence of the reasoning under it,
 * changing about once a second. Done: "Thought for 3s ›", which opens to the whole reasoning; with no reasoning
 * (models that do not send it) only the time is shown and nothing opens.
 */
@Composable
fun ThoughtRow(text: String, startedAt: Long, endedAt: Long?, modifier: Modifier = Modifier, now: () -> Long = System::currentTimeMillis) {
    val t = tint
    val live = endedAt == null
    val hasText = text.isNotBlank()
    var open by rememberSaveable(startedAt) { mutableStateOf(false) }
    // Seconds tick once a second while live; the end time fixes them.
    var secs by remember(startedAt) { mutableIntStateOf(ThinkText.seconds(startedAt, endedAt ?: now())) }
    LaunchedEffect(startedAt, endedAt) {
        if (endedAt != null) { secs = ThinkText.seconds(startedAt, endedAt); return@LaunchedEffect }
        while (true) { secs = ThinkText.seconds(startedAt, now()); delay(1000 - (now() - startedAt) % 1000) } // clock: the seconds counter
    }
    // The ticker follows the growing text, a sentence when there is one, at most one swap per 0.8 s: the first
    // words show as soon as they arrive (a real plan can think for under two seconds, measured 11-18), later
    // ones wait for the slot and only the newest is shown.
    val latestText by rememberUpdatedState(text)
    var line by remember(startedAt) { mutableStateOf(ThinkText.latest(text)) }
    LaunchedEffect(startedAt, live) {
        if (!live) return@LaunchedEffect
        var swappedAt = Long.MIN_VALUE / 2
        snapshotFlow { ThinkText.latest(latestText) }.distinctUntilChanged().collectLatest { l ->
            // Nothing shown yet: no slot to wait for.
            val wait = if (line == null) 0 else 800 - (now() - swappedAt)
            if (wait > 0) delay(wait) // clock: reading pace of the live line
            line = l; if (l != null) swappedAt = now()
        }
    }

    val canOpen = !live && hasText
    val shownLabel = stringResource(R.string.think_open_label)
    val hiddenLabel = stringResource(R.string.think_close_label)
    Column(modifier.fillMaxWidth()) {
        Row(
            Modifier
                .then(if (canOpen) Modifier.clickable(role = Role.Button, onClickLabel = if (open) hiddenLabel else shownLabel) { open = !open } else Modifier)
                .semantics { if (canOpen) stateDescription = if (open) shownLabel else hiddenLabel }
                .heightIn(min = 48.dp).padding(start = 4.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val style = TextStyle(color = t.secondaryLabel, fontSize = IosType.subheadline, fontFeatureSettings = "tnum")
            AnimatedContent(live, transitionSpec = { fadeIn(Physics.quick()) togetherWith fadeOut(Physics.quick()) }, label = "think-head") { l ->
                if (l) Row(verticalAlignment = Alignment.CenterVertically) {
                    BasicText(stringResource(R.string.think_live), Modifier.shimmer(t.label), style = style.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Medium))
                    BasicText(" · " + stringResource(R.string.think_secs, secs), style = style.copy(color = t.tertiaryLabel))
                } else BasicText(stringResource(R.string.think_done, secs), style = style)
            }
            if (canOpen) {
                val turn by animateFloatAsState(if (open) 90f else 0f, spring(0.8f, 500f), label = "chev")
                GlyphIcon(Glyph.Chevron, t.tertiaryLabel, Modifier.padding(start = 2.dp).graphicsLayer { rotationZ = turn }, size = 14.dp, weight = 1.8.dp)
            }
        }
        // Live: the newest sentence, one line, each new one rising in as the old one leaves.
        AnimatedVisibility(live && line != null, enter = fadeIn(Physics.quick()), exit = fadeOut(Physics.quick()) + shrinkVertically(Physics.fold())) {
            Quote {
                AnimatedContent(line, transitionSpec = {
                    (fadeIn(Physics.quick()) + slideInVertically(Physics.quick()) { it / 3 }) togetherWith (fadeOut(Physics.quick()) + slideOutVertically(Physics.quick()) { -it / 3 })
                }, label = "think-line") { l ->
                    BasicText(l.orEmpty(), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote, lineHeight = 17.sp))
                }
            }
        }
        // Done and opened: the whole reasoning.
        AnimatedVisibility(canOpen && open, enter = expandVertically(Physics.fold(), expandFrom = Alignment.Top) + fadeIn(Physics.quick()),
            exit = shrinkVertically(Physics.fold(), shrinkTowards = Alignment.Top) + fadeOut(Physics.quick())) {
            Quote(Modifier.padding(bottom = 6.dp)) {
                BasicText(text.trim(), style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote, lineHeight = 18.sp))
            }
        }
    }
}

/** Reasoning text hangs off a thin line on the left, under the header. */
@Composable
private fun Quote(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val t = tint
    Row(modifier.padding(start = 6.dp, end = 24.dp).height(IntrinsicSize.Min)) {
        Box(Modifier.width(2.dp).fillMaxHeight().background(t.line))
        Box(Modifier.padding(start = 10.dp, top = 1.dp, bottom = 1.dp)) { content() }
    }
}

/**
 * A light that passes over the text, left to right, every 1.6 s. Drawn on top of the glyphs only (SrcAtop on an
 * offscreen layer) and read in the draw phase, so it never recomposes; still when covered or motion is reduced.
 */
@Composable
private fun Modifier.shimmer(glint: Color): Modifier {
    if (rememberReducedMotion()) return this
    val sweep = rememberInfiniteTransition(label = "shimmer").animateFloat(-0.4f, 1.4f,
        infiniteRepeatable(tween(1600, easing = LinearEasing), RepeatMode.Restart), label = "x") // ambient: a clock, not a response
    return this.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithCache {
        val band = size.width * 0.35f
        onDrawWithContent {
            drawContent()
            val x = sweep.value * size.width
            drawRect(Brush.linearGradient(listOf(glint.copy(alpha = 0f), glint, glint.copy(alpha = 0f)), Offset(x - band, 0f), Offset(x + band, 0f)), blendMode = BlendMode.SrcAtop)
        }
    }
}
