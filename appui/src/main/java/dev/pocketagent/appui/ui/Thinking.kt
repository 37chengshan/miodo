package dev.pocketagent.appui.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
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
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketagent.appui.R
import dev.pocketagent.appui.glass.rememberReducedMotion
import kotlinx.coroutines.delay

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
 * The model thinking (Figma A, tt 11-28: the old one-line ticker is gone).
 * Live: a soft panel, "✦ Thinking · 3s" with a light passing over the word, and the newest two lines of the
 * reasoning under it, the older lines fading off the top. Done: one quiet line "✦ Thought for 3s ›" that opens to
 * the whole reasoning in the same panel; with no reasoning (models that do not send it) only the time is shown and
 * nothing opens.
 */
@Composable
fun ThoughtRow(
    text: String,
    startedAt: Long,
    endedAt: Long?,
    modifier: Modifier = Modifier,
    now: () -> Long = System::currentTimeMillis,
    expandedByDefault: Boolean? = null,
    /** False when the producer cannot say how long it thought: the line then says nothing about time. */
    timed: Boolean = true,
) {
    val t = tint
    val live = endedAt == null
    val hasText = text.isNotBlank()
    var userExpansion by rememberSaveable(startedAt) { mutableStateOf<Boolean?>(null) }
    // Open while it thinks; once the answer comes it folds to one line (device walk 11-28: an open thought pushed the
    // answer a screen down). A tap opens it again.
    val open = userExpansion ?: expandedByDefault ?: live
    val reduced = rememberReducedMotion()
    // Seconds tick once a second while live; the end time fixes them.
    var secs by remember(startedAt) { mutableIntStateOf(ThinkText.seconds(startedAt, endedAt ?: now())) }
    LaunchedEffect(startedAt, endedAt) {
        if (endedAt != null) { secs = ThinkText.seconds(startedAt, endedAt); return@LaunchedEffect }
        while (true) { secs = ThinkText.seconds(startedAt, now()); delay(1000 - (now() - startedAt) % 1000) } // clock: the seconds counter
    }
    val canOpen = !live && hasText
    val panel = live || (canOpen && open)
    val shownLabel = stringResource(R.string.think_open_label)
    val hiddenLabel = stringResource(R.string.think_close_label)
    val openState = stringResource(R.string.think_state_open)
    val closedState = stringResource(R.string.think_state_closed)
    val shape = RoundedCornerShape(14.dp)
    val ground by animateColorAsState(if (panel) t.tertiaryFill else t.tertiaryFill.copy(alpha = 0f), Physics.quick(), label = "think-ground")
    Column(modifier.fillMaxWidth().clip(shape).background(ground)) {
        Row(
            Modifier
                .then(if (canOpen) Modifier.clickable(role = Role.Button, onClickLabel = if (open) hiddenLabel else shownLabel) { userExpansion = !open } else Modifier)
                // The state, said as a state (it read "收起思考过程", an action, while the row was folded).
                .semantics { if (canOpen) stateDescription = if (open) openState else closedState }
                .fillMaxWidth().heightIn(min = if (canOpen) 48.dp else 36.dp).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val style = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote, fontFeatureSettings = "tnum")
            AnimatedContent(live, transitionSpec = {
                if (reduced) androidx.compose.animation.EnterTransition.None togetherWith androidx.compose.animation.ExitTransition.None
                else (fadeIn(Physics.quick()) togetherWith fadeOut(Physics.quick())).using(null)
            }, label = "think-head") { l ->
                // Live: the brand-blue dot matrix (tt 11-28); done: the quiet sparkle. Inside the crossfade, so icon and words change together.
                if (l) Row(verticalAlignment = Alignment.CenterVertically) {
                    ThinkingDots(t.blue, Modifier.padding(end = 6.dp))
                    BasicText(stringResource(R.string.think_live), Modifier.shimmer(t.blue), style = style.copy(color = t.tertiaryLabel, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold))
                    if (timed) BasicText(" · " + stringResource(R.string.think_secs, secs), style = style.copy(color = t.tertiaryLabel))
                } else Row(verticalAlignment = Alignment.CenterVertically) {
                    GlyphIcon(Glyph.Sparkle, t.tertiaryLabel, Modifier.padding(end = 6.dp), size = 13.dp)
                    BasicText(if (timed) stringResource(R.string.think_done, secs) else stringResource(R.string.think_untimed), style = style)
                }
            }
            if (canOpen) {
                val turn by animateFloatAsState(if (open) 90f else 0f, if (reduced) androidx.compose.animation.core.snap() else spring(0.8f, 500f), label = "chev")
                GlyphIcon(Glyph.Chevron, t.tertiaryLabel, Modifier.padding(start = 2.dp).graphicsLayer { rotationZ = turn }, size = 13.dp, weight = 1.8.dp)
            }
        }
        val body = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote, lineHeight = 18.sp)
        val reasoning: @Composable () -> Unit = {
            if (live) {
                // The newest two lines: a fixed two-line window kept scrolled to the end, older lines fading off the top.
                val scroll = rememberScrollState()
                LaunchedEffect(text) { scroll.scrollTo(scroll.maxValue) }
                val window = with(androidx.compose.ui.platform.LocalDensity.current) { (body.lineHeight * 2).toDp() }
                BasicText(
                    if (text.isBlank()) stringResource(R.string.think_wait_output) else text.trim(),
                    Modifier.padding(start = 31.dp, end = 14.dp, bottom = 12.dp).height(window).fadeTop().verticalScroll(scroll),
                    style = body,
                )
            } else {
                BasicText(text.trim(), Modifier.padding(start = 31.dp, end = 14.dp, bottom = 12.dp), style = body)
            }
        }
        if (reduced) {
            if (panel) reasoning()
        } else {
            AnimatedVisibility(
                visible = panel,
                enter = expandVertically(Physics.fold(), expandFrom = Alignment.Top) + fadeIn(Physics.quick()),
                exit = shrinkVertically(Physics.fold(), shrinkTowards = Alignment.Top) + fadeOut(Physics.quick()),
                content = { reasoning() },
            )
        }
    }
}

/** The top 30 % of the content fades out, so a scrolled window reads as "there is more above". */
private fun Modifier.fadeTop(): Modifier = this.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithCache {
    val fade = Brush.verticalGradient(0f to Color.Transparent, 0.45f to Color.Black, startY = 0f, endY = size.height)
    onDrawWithContent { drawContent(); drawRect(fade, blendMode = BlendMode.DstIn) }
}

/**
 * A brand-coloured band that passes over grey text, left to right, every 1.6 s (the reference video's word sweep). Drawn on top of the glyphs only (SrcAtop on an
 * offscreen layer) and read in the draw phase, so it never recomposes; still when covered or motion is reduced.
 */
@Composable
internal fun Modifier.shimmer(glint: Color): Modifier {
    // Reduced motion: the word simply takes the band's colour.
    if (rememberReducedMotion()) return this.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
        .drawWithCache { onDrawWithContent { drawContent(); drawRect(glint, blendMode = BlendMode.SrcAtop) } }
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
