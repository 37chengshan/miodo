package dev.pocketagent.appui.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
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
import androidx.compose.ui.draw.clipToBounds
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

/** A live label said Grok's way: a short grey verb ("搜索中" / "打开"), then its dark target ("m6mini" / "设置"). */
internal object StatusWords {
    private val prosePrefixes = setOf("searching for", "summarizing", "thinking about", "analyzing", "reading about")

    fun split(label: String?): Pair<String, String?>? {
        val s = label?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val lower = s.lowercase()
        // Complete English narrative descriptions ("Searching for information on...", "Summarizing the...") stay uniform grey.
        if (prosePrefixes.any { lower.startsWith(it) }) return s to null
        // Chinese progressive status phrases starting with "正在" (e.g. "正在思考", "正在分析") stay uniform grey without splitting.
        if (s.startsWith("正在") && !s.contains(' ')) return s to null
        // Explicit space separator: e.g. "搜索中 m6mini" -> ("搜索中", "m6mini"), "打开 微信" -> ("打开", "微信").
        val sp = s.indexOf(' ')
        if (sp in 1 until s.length - 1) {
            val head = s.substring(0, sp).trim()
            val tail = s.substring(sp + 1).trim()
            if (head.isNotEmpty() && tail.isNotEmpty()) {
                val headIsCjk = head.all { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }
                if (headIsCjk && head.length <= 4) return head to tail
                if (!headIsCjk && head.length <= 12) return head to tail
            }
        }
        // Compact Chinese step without space: 3-char progressive verbs ("搜索中..." / "查找中...") or 2-char verbs ("打开设置").
        if (s.length > 3 && s.take(3).all { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN } && s[2] == '中') {
            return s.take(3) to s.drop(3).trimStart()
        }
        if (s.length > 3 && s.take(2).all { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }) {
            return s.take(2) to s.drop(2)
        }
        return s to null
    }
}

private data class LiveStatusRollKey(
    val showText: Boolean,
    val verb: String,
    val stepDetail: String?,
)

/** How the live / completed reasoning stream is displayed in chat rows. */
enum class ReasoningDisplayMode(val wire: String) {
    SingleLineTicker("ticker"),
    Expanded("expanded"),
    Compact("compact");

    companion object {
        const val PREFS = "miodo_ui_prefs"
        const val KEY = "reasoning_display_mode"

        fun fromWire(wire: String?): ReasoningDisplayMode =
            entries.firstOrNull { it.wire == wire } ?: SingleLineTicker

        fun read(context: android.content.Context): ReasoningDisplayMode =
            fromWire(context.applicationContext.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).getString(KEY, null))

        fun write(context: android.content.Context, mode: ReasoningDisplayMode) {
            context.applicationContext.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
                .edit().putString(KEY, mode.wire).apply()
        }
    }
}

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

    /**
     * Live streaming tail that advances on every incoming reasoning delta rather than freezing on the previous
     * finished sentence while a long new sentence is still streaming.
     */
    /** How many sentences have ended: the one-line live preview rolls each time this grows. */
    fun sentenceCount(text: String): Int = text.count { it in enders }

    fun liveTail(text: String, maxChars: Int = 140): String? {
        val compact = text.trim().replace(Regex("[ \t\r\n]+"), " ")
        if (compact.isEmpty()) return null
        return if (compact.length <= maxChars) compact else "…" + compact.takeLast(maxChars)
    }

    /** Whole seconds, at least 1: a reply that took 0.4 s did not think for "0 seconds". */
    fun seconds(fromMs: Long, toMs: Long): Int = (((toMs - fromMs).coerceAtLeast(0) + 500) / 1000).toInt().coerceAtLeast(1)

    private val quoted = Regex("\"[^\"]*\"|“[^”]*”|「[^」]*」|『[^』]*』|\\([^)]*\\)|（[^）]*）|`[^`]*`")
    private val cjk = Regex("[\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}\\p{IsHangul}]")
    private val latinWord = Regex("[A-Za-z]+")

    /**
     * S5 (12-01): the reasoning is mostly not in [language], the app's ("zh", "en"…): CJK characters against Latin
     * words, so "点击 Display & touch。" is Chinese; quoted or bracketed names do not count. Too little text is not foreign.
     */
    fun foreign(text: String, language: String): Boolean {
        val s = quoted.replace(text, " ")
        val c = cjk.findAll(s).count()
        val w = latinWord.findAll(s).count()
        if (c + w < 4) return false
        return if (language in CJK_APP) w > c else c > w
    }

    private val CJK_APP = setOf("zh", "ja", "ko")
}

/**
 * The model thinking, one quiet line like Grok's (tt 11-29): live "⣿ Thinking · 3s ›" with the dot matrix and a
 * light passing over the word and its newest sentence beside it; done "✦ Thought for 3s ›". No panel behind it; a
 * tap on the done line opens the whole reasoning under it. With no reasoning nothing opens.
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
    /** Live only: what the run is doing now (a step under way, a wait), said in place of "thinking" and its sentence. */
    liveLabel: String? = null,
    /** What the live sphere does (thinking / a step under way / waiting on the owner). */
    liveMode: DotMode = DotMode.Thinking,
    /** Optional display mode override (single-line ticker / default expanded / compact steps only). */
    displayMode: ReasoningDisplayMode? = null,
    /** When true during live task runs, shows a compact streaming preview tail below the header so reasoning deltas visibly flow in real time. */
    liveStreamPreview: Boolean = false,
    /** Optional current-turn streaming text for the live ticker/preview when [text] holds cumulative reasoning across turns. */
    liveStreamText: String? = null,
) {
    val t = tint
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val storedDisplayMode = remember(ctx) { ReasoningDisplayMode.read(ctx) }
    var prefDisplayMode by remember(storedDisplayMode) { mutableStateOf(storedDisplayMode) }
    androidx.compose.runtime.DisposableEffect(ctx) {
        val prefs = ctx.applicationContext.getSharedPreferences(ReasoningDisplayMode.PREFS, android.content.Context.MODE_PRIVATE)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == ReasoningDisplayMode.KEY) prefDisplayMode = ReasoningDisplayMode.read(ctx)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val liveModePref = displayMode ?: prefDisplayMode
    val live = endedAt == null
    val hasText = text.isNotBlank()
    var userExpansion by rememberSaveable(startedAt) { mutableStateOf<Boolean?>(null) }
    val reduced = rememberReducedMotion()
    // Grok intro cadence: when live with neither reasoning text nor a tool label yet, show only the spinning sphere
    // for the first ~2.5s before rolling in "正在思考" (immediately skipped the moment any text or liveLabel arrives).
    var introReady by remember(startedAt) { mutableStateOf(hasText || liveLabel != null || (now() - startedAt) >= 2_500L) }
    LaunchedEffect(startedAt, endedAt, hasText, liveLabel) {
        if (endedAt != null || hasText || liveLabel != null) {
            introReady = true
            return@LaunchedEffect
        }
        val waitMs = (2_500L - (now() - startedAt)).coerceAtLeast(0L)
        if (waitMs > 0L) delay(waitMs)
        introReady = true
    }

    // Seconds tick once a second while live; the end time fixes them.
    var secs by remember(startedAt) { mutableIntStateOf(ThinkText.seconds(startedAt, endedAt ?: now())) }
    LaunchedEffect(startedAt, endedAt) {
        if (endedAt != null) { secs = ThinkText.seconds(startedAt, endedAt); return@LaunchedEffect }
        while (true) { secs = ThinkText.seconds(startedAt, now()); delay(1000 - (now() - startedAt) % 1000) } // clock: the seconds counter
    }
    // F19: allow click-to-expand both while live (streaming thought) and after completion whenever text exists.
    val canOpen = hasText && liveModePref != ReasoningDisplayMode.Compact
    val defaultOpen = expandedByDefault ?: (liveModePref == ReasoningDisplayMode.Expanded)
    val panel = canOpen && (userExpansion ?: defaultOpen)
    val shownLabel = stringResource(R.string.think_open_label)
    val hiddenLabel = stringResource(R.string.think_close_label)
    val openState = stringResource(R.string.think_state_open)
    val closedState = stringResource(R.string.think_state_closed)
    val shape = RoundedCornerShape(Radius.row)
    Column(modifier.fillMaxWidth()) {
        Row(
            Modifier
                .then(if (canOpen) Modifier.clip(shape).clickable(role = Role.Button, onClickLabel = if (panel) hiddenLabel else shownLabel) { userExpansion = !panel } else Modifier)
                // The state, said as a state (it read "收起思考过程", an action, while the row was folded).
                .semantics { if (canOpen) stateDescription = if (panel) openState else closedState }
                // U1 (tt 11-30): one height whether or not there is reasoning to open — the first sentence used to grow
                // the row by 12dp and push the card under it down.
                .heightIn(min = 48.dp).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val style = TextStyle(color = t.secondaryLabel, fontSize = IosType.subheadline, fontFeatureSettings = "tnum")
            val previewTail = if (live && liveStreamPreview && !panel && liveModePref != ReasoningDisplayMode.Compact) {
                ThinkText.liveTail(liveStreamText ?: text, maxChars = 140)
            } else null
            AnimatedContent(live, transitionSpec = {
                if (reduced) EnterTransition.None togetherWith ExitTransition.None
                else (fadeIn(Physics.quick()) togetherWith fadeOut(Physics.quick())).using(null)
            }, label = "think-head") { l ->
                // Live: multi-state Grok dot constellation + vertical rolling status text (~240ms); done: still sphere.
                if (l) Row(verticalAlignment = Alignment.CenterVertically) {
                    ThinkingDots(t.label, Modifier.padding(end = 8.dp), size = 18.dp, mode = liveMode)
                    val activeStream = liveStreamText ?: text
                    // When the dedicated live streaming preview below the header is showing, keep the header clean
                    // (no duplicated sentence) so the streaming body owns the live text cleanly.
                    val streamDetail = if (liveLabel == null && previewTail == null && liveModePref != ReasoningDisplayMode.Compact) {
                        ThinkText.latest(activeStream)
                    } else null
                    val (verb, detail) = StatusWords.split(liveLabel) ?: (stringResource(R.string.think_live) to streamDetail)
                    val showText = introReady || hasText || liveLabel != null
                    val rollKey = LiveStatusRollKey(
                        showText = showText,
                        verb = verb,
                        stepDetail = if (liveLabel != null) detail else null,
                    )
                    AnimatedContent(
                        targetState = rollKey,
                        modifier = Modifier.weight(1f, fill = false).clipToBounds(),
                        transitionSpec = {
                            if (reduced) {
                                EnterTransition.None togetherWith ExitTransition.None
                            } else {
                                (
                                    slideInVertically(tween(240, easing = FastOutSlowInEasing)) { height -> height } +
                                        fadeIn(tween(210, easing = FastOutSlowInEasing))
                                    ) togetherWith (
                                    slideOutVertically(tween(240, easing = FastOutSlowInEasing)) { height -> -height } +
                                        fadeOut(tween(170, easing = FastOutSlowInEasing))
                                    )
                            }
                        },
                        label = "think-status-roll",
                    ) { key ->
                        if (key.showText) {
                            val activeDetail = key.stepDetail ?: streamDetail
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                BasicText(key.verb, Modifier.shimmer(t.label), maxLines = 1, style = style.copy(color = t.secondaryLabel))
                                activeDetail?.let {
                                    BasicText(
                                        it,
                                        Modifier.padding(start = 6.dp).weight(1f, fill = false),
                                        style = style.copy(color = t.label),
                                        maxLines = 1,
                                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        } else {
                            Spacer(Modifier.height(18.dp))
                        }
                    }
                    if (timed && showText) BasicText(" · " + stringResource(R.string.think_secs, secs), style = style.copy(color = t.secondaryLabel))
                } else Row(verticalAlignment = Alignment.CenterVertically) {
                    // The same ball, gone still (tt 11-29): one mark for the whole life of the line.
                    ThinkingDots(t.secondaryLabel, Modifier.padding(end = 8.dp), size = 18.dp, mode = DotMode.Done)
                    BasicText(if (timed) stringResource(R.string.think_done, secs) else stringResource(R.string.think_untimed), style = style)
                }
            }
            if (canOpen) {
                val turn by animateFloatAsState(if (panel) 90f else 0f, if (reduced) androidx.compose.animation.core.snap() else spring(0.8f, 500f), label = "chev")
                GlyphIcon(Glyph.Chevron, t.secondaryLabel, Modifier.padding(start = 4.dp).graphicsLayer { rotationZ = turn }, size = IconSize.small, weight = IconStroke.regular)
            }
        }
        val body = TextStyle(color = t.secondaryLabel, fontSize = IosType.footnote, lineHeight = 18.sp)
        // tt 12-02 (Grok): the live preview is one line; each new sentence rolls up into it and replaces the last.
        val streamSource = liveStreamText ?: text
        val streamPreview = if (live && liveStreamPreview && !panel && liveModePref != ReasoningDisplayMode.Compact) {
            ThinkText.latest(streamSource)
        } else null
        if (streamPreview != null) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 10.dp, end = 12.dp, bottom = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    Modifier
                        .width(2.dp)
                        .heightIn(min = 18.dp)
                        .clip(RoundedCornerShape(1.dp))
                        .background(t.line),
                )
                AnimatedContent(
                    targetState = streamPreview,
                    modifier = Modifier.weight(1f).clipToBounds(),
                    contentKey = { ThinkText.sentenceCount(streamSource) },
                    transitionSpec = {
                        if (reduced) EnterTransition.None togetherWith ExitTransition.None
                        else (slideInVertically(tween(240, easing = FastOutSlowInEasing)) { h -> h } + fadeIn(tween(210, easing = FastOutSlowInEasing))) togetherWith
                            (slideOutVertically(tween(240, easing = FastOutSlowInEasing)) { h -> -h } + fadeOut(tween(170, easing = FastOutSlowInEasing)))
                    },
                    label = "think-preview-roll",
                ) { line ->
                    BasicText(
                        line,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        style = body,
                    )
                }
            }
        }
        val reasoning: @Composable () -> Unit = {
            BasicText(text.trim(), Modifier.padding(start = 23.dp, end = 14.dp, bottom = 8.dp), style = body)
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

/**
 * A brand-coloured band that passes over grey text, left to right, every 1.6 s (the reference video's word sweep). Drawn on top of the glyphs only (SrcAtop on an
 * offscreen layer) and read in the draw phase, so it never recomposes; still when covered or motion is reduced.
 */
@Composable
internal fun Modifier.shimmer(glint: Color): Modifier {
    val covered = dev.pocketagent.appui.glass.LocalCovered.current
    // Reduced motion or covered: stop ambient infinite clock so hidden screens spend 0 frames.
    if (rememberReducedMotion() || covered) return this.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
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
