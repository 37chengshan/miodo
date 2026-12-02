package dev.pocketagent.appui.ui

import android.graphics.BlurMaskFilter
import android.graphics.Paint as AndroidPaint
import android.graphics.Typeface
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketagent.appui.glass.LocalCovered
import dev.pocketagent.appui.glass.pressableScale
import dev.pocketagent.appui.glass.rememberReducedMotion
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Visual mode of the voice stage, faithfully aligned with `tt-reference.mp4`:
 * - [Idle]: calm charcoal card + placeholder copy + microphone button (no wave).
 * - [Listening]: full-width centered ASCII/Pixel mountain pulsing with speech + comet particle arcs + word/char decode + `● 0:02`.
 * - [Thinking]: transcript stays crisp while the mountain collapses into a low 1–2 row ember ridge and gently fades out; `● thinking` + `…`.
 * - [Speaking]: assistant-paced wave pulsing with TTS playback amplitude.
 * - [Muted]: quiet minimal horizon.
 */
enum class AsciiStageMode {
    Idle,
    Listening,
    Thinking,
    Speaking,
    Muted,
}

/**
 * Reference visual variants:
 * - [Ascii] (Variant A, default): dense monospace ASCII character mountain & micro-glyph particle stream.
 * - [Pixel] (Variant B, switchable): rounded square pixel-dot grid mountain & luminous square particles.
 */
enum class VoiceWaveVariant(val wire: String) {
    Ascii("ascii"),
    Pixel("pixel");

    companion object {
        fun fromWire(raw: String?): VoiceWaveVariant =
            entries.firstOrNull { it.wire == raw } ?: Ascii
    }
}

/** Three icon states of the bottom-right dark circular button in the reference video. */
enum class VoiceMorphButtonMode {
    Mic,
    Stop,
    Thinking,
}

/** Exact charcoal stage palette sampled from `tt-reference.mp4` (Card A/B). */
internal object VoiceStagePalette {
    val CardBackground = Color(0xFF1E1E1E)
    val CardBorder = Color(0xFF303033)
    val TextPrimary = Color(0xFFFEFEFE)
    val TextPlaceholder = Color(0xFF76767B)
    val TextListeningPlaceholder = Color(0xFF848489)
    val BadgeText = Color(0xFF8E8E93)
    val BadgeDotLive = Color(0xFFF2F2F4)
    val BadgeDotThinking = Color(0xFF9A9AA0)
    val ButtonFill = Color(0xFF343436)
    val ButtonBorder = Color(0x18FFFFFF)
    val ButtonIcon = Color(0xFFFAFAFA)
    val SubButtonFill = Color(0xFF2B2B2E)
    val SubButtonBorder = Color(0x16FFFFFF)
    val SubButtonIcon = Color(0xFFB4B4BA)
    val WaveInk = Color(0xFFFFFFFF)
    val CardCorner = 26.dp
}

/**
 * Pure deterministic scramble-decode text builder + streaming word/CJK tokenizer + mountain density math.
 * Kept pure for fast JVM unit tests.
 */
internal object AsciiScrambleDecoder {
    private val SCRAMBLE_GLYPHS = charArrayOf(
        '#', '%', '&', '$', '8', 'W', 'M', 'B', '*', '+', '=', '?', ':', '~', '/', 'x', 'z',
    )

    // Full-width glyphs preserve exact 1em width while decoding Chinese characters so CJK lines never jitter horizontally.
    private val CJK_SCRAMBLE_GLYPHS = charArrayOf(
        '＃', '％', '＆', '＄', '＠', '＊', '＋', '＝', '？', '：', '～', '░', '▒', '▓',
    )

    // Six-tier ASCII density gradient matching the reference mountain core ($ # & M 8 W B) out to delicate skirts (1 j t / : .).
    private val DENSE_CORE = charArrayOf('$', '#', '&', 'M', '8', 'W', 'B', '%', '@')
    private val UPPER_CORE = charArrayOf('*', '0', 'Q', 'O', 'K', 'H', 'U', 'X', 'Z', 'A')
    private val MID_SLOPE = charArrayOf('m', 'w', 'p', 'q', 'b', 'd', 'h', 'k', 'a', 'o', 'L', 'J', 'C')
    private val OUTER_SLOPE = charArrayOf('v', 'u', 'n', 'x', 'z', 'c', 'r', 'j', 'f', 't', '1')
    private val SKIRT_EDGE = charArrayOf('/', '\\', ')', '(', ']', '[', 'l', 'i', '!', '?')
    private val MIST_CREST = charArrayOf(':', ';', '~', '-', '.', ',')

    fun isCjkChar(ch: Char): Boolean {
        val code = ch.code
        return (code in 0x4E00..0x9FFF) ||
            (code in 0x3400..0x4DBF) ||
            (code in 0x3040..0x30FF) ||
            (code in 0xAC00..0xD7AF)
    }

    /**
     * Splits incremental ASR text into natural drop-in chunks:
     * - English/Latin text splits per word (keeping leading whitespace attached to its word).
     * - CJK text splits character-by-character (trailing punctuation attached to the preceding character)
     *   so Chinese phrases land one crisp character at a time instead of popping in whole clauses.
     */
    fun tokenizeForStream(delta: String): List<String> {
        if (delta.isEmpty()) return emptyList()
        val out = ArrayList<String>()
        var i = 0
        val n = delta.length
        while (i < n) {
            val start = i
            while (i < n && delta[i].isWhitespace()) i++
            if (i >= n) {
                out.add(delta.substring(start, n))
                break
            }
            val ch = delta[i]
            if (isCjkChar(ch)) {
                i++
                // Keep trailing CJK/ASCII punctuation attached to the character it closes.
                while (i < n && isClosingPunct(delta[i])) i++
                out.add(delta.substring(start, i))
            } else {
                while (i < n && !delta[i].isWhitespace() && !isCjkChar(delta[i])) i++
                out.add(delta.substring(start, i))
            }
        }
        return out
    }

    private fun isClosingPunct(ch: Char): Boolean =
        ch in "，。、！？；：,.!?;:）」』”’\"')]"

    /**
     * Single-tail scramble decoder (preserves original signature and contract for JVM unit tests).
     */
    fun buildDecodedAnnotatedString(
        rawText: String,
        settledPrefixLen: Int,
        revealProgress: Float,
        tickSeed: Int,
        primaryColor: Color,
        scrambleColor: Color,
    ): AnnotatedString {
        if (rawText.isEmpty()) return AnnotatedString("")
        val clampedPrefix = settledPrefixLen.coerceIn(0, rawText.length)
        val tailLen = rawText.length - clampedPrefix
        if (tailLen <= 0 || revealProgress >= 0.999f) {
            return buildAnnotatedString {
                withStyle(SpanStyle(color = primaryColor)) { append(rawText) }
            }
        }
        val active = listOf(ActiveDecodeSpan(clampedPrefix, rawText.length, revealProgress.coerceIn(0f, 1f)))
        return buildMultiSpanDecodedString(
            rawText = rawText,
            activeSpans = active,
            tickSeed = tickSeed,
            primaryColor = primaryColor,
            scrambleColor = scrambleColor,
        )
    }

    /** Multi-span pipeline decoder allowing consecutive words/characters to decode smoothly in staggered overlap. */
    fun buildMultiSpanDecodedString(
        rawText: String,
        activeSpans: List<ActiveDecodeSpan>,
        tickSeed: Int,
        primaryColor: Color,
        scrambleColor: Color,
    ): AnnotatedString {
        if (rawText.isEmpty()) return AnnotatedString("")
        if (activeSpans.isEmpty()) {
            return buildAnnotatedString {
                withStyle(SpanStyle(color = primaryColor)) { append(rawText) }
            }
        }
        val earliestActive = activeSpans.minOf { it.start }.coerceIn(0, rawText.length)
        return buildAnnotatedString {
            if (earliestActive > 0) {
                withStyle(SpanStyle(color = primaryColor)) {
                    append(rawText.substring(0, earliestActive))
                }
            }
            for (idx in earliestActive until rawText.length) {
                val ch = rawText[idx]
                if (ch.isWhitespace()) {
                    append(ch)
                    continue
                }
                val span = activeSpans.firstOrNull { idx in it.start until it.end }
                if (span == null || span.progress >= 0.999f) {
                    withStyle(SpanStyle(color = primaryColor)) { append(ch) }
                    continue
                }
                val spanLen = (span.end - span.start).coerceAtLeast(1)
                val charPos = idx - span.start
                // Stagger left-to-right convergence across the word/chunk.
                val localFrac = ((span.progress * (spanLen + 1.4f)) - charPos * 0.72f).coerceIn(0f, 1f)
                when {
                    localFrac >= 0.96f -> {
                        withStyle(SpanStyle(color = primaryColor)) { append(ch) }
                    }
                    localFrac >= 0.56f -> {
                        // Converged to true glyph with a soft defocus halo that tightens into razor-sharp text.
                        val focus = ((localFrac - 0.56f) / 0.40f).coerceIn(0f, 1f)
                        val blur = (1f - focus) * 11f
                        withStyle(
                            SpanStyle(
                                color = primaryColor.copy(alpha = 0.62f + 0.38f * focus),
                                shadow = if (blur > 0.6f) Shadow(
                                    color = primaryColor.copy(alpha = 0.58f * (1f - focus)),
                                    offset = Offset.Zero,
                                    blurRadius = blur,
                                ) else null,
                            ),
                        ) {
                            append(ch)
                        }
                    }
                    else -> {
                        // Scramble phase: soft glowing blurred glyph cycling rapidly as particles impact.
                        val h = abs((idx * 73856093) xor (tickSeed * 19349663) xor ch.code)
                        val cjk = isCjkChar(ch)
                        val glyph = if (cjk) {
                            CJK_SCRAMBLE_GLYPHS[h % CJK_SCRAMBLE_GLYPHS.size]
                        } else {
                            SCRAMBLE_GLYPHS[h % SCRAMBLE_GLYPHS.size]
                        }
                        val alpha = (0.34f + 0.52f * (localFrac / 0.56f)).coerceIn(0.28f, 0.86f)
                        withStyle(
                            SpanStyle(
                                color = scrambleColor.copy(alpha = alpha),
                                fontFamily = if (cjk) FontFamily.Default else FontFamily.Monospace,
                                shadow = Shadow(
                                    color = primaryColor.copy(alpha = 0.48f),
                                    offset = Offset.Zero,
                                    blurRadius = 12f,
                                ),
                            ),
                        ) {
                            append(glyph)
                        }
                    }
                }
            }
        }
    }

    /** Computes the normalized height `[0f..1f]` of the centered Gaussian ASCII mountain at `u in [-1f, 1f]`. */
    fun mountainEnvelope(u: Float, energy: Float, phaseRad: Float): Float {
        val clampedEnergy = energy.coerceIn(0.04f, 1f)
        // Subtle organic peak sway around center so the crest breathes alive like the reference video.
        val sway = 0.045f * sin(phaseRad * 0.9f) + 0.025f * cos(phaseRad * 1.65f)
        val du = u - sway
        val sigma = 0.24f + 0.14f * clampedEnergy
        val central = exp(-(du * du) / (2f * sigma * sigma))
        val broadBase = 0.44f * exp(-(u * u) / (2f * 0.48f * 0.48f))
        val leftShoulder = 0.34f * exp(-((u + 0.27f) * (u + 0.27f)) / 0.036f) * (0.58f + 0.42f * sin(phaseRad * 1.85f + 1.2f))
        val rightShoulder = 0.32f * exp(-((u - 0.25f) * (u - 0.25f)) / 0.034f) * (0.58f + 0.42f * cos(phaseRad * 1.45f + 0.5f))
        val ripple = 0.85f + 0.15f * sin(phaseRad * 2.8f + u * 9.0f) * cos(phaseRad * 1.7f - u * 5.0f)
        val skirtFade = (1f - abs(u).coerceIn(0f, 1f)).let { it * it * (3f - 2f * it) }
        return (((central * 0.78f + broadBase * 0.45f + leftShoulder + rightShoulder) * ripple) * clampedEnergy * skirtFade).coerceIn(0f, 1f)
    }

    /** Picks an ASCII character matching visual density `intensity in [0f..1f]` with deterministic shimmer. */
    fun glyphForIntensity(intensity: Float, col: Int, row: Int, tick: Int): Char {
        val h = abs((col * 73856093) xor (row * 19349663) xor (tick * 83492791))
        return when {
            intensity >= 0.80f -> DENSE_CORE[h % DENSE_CORE.size]
            intensity >= 0.64f -> UPPER_CORE[h % UPPER_CORE.size]
            intensity >= 0.48f -> MID_SLOPE[h % MID_SLOPE.size]
            intensity >= 0.32f -> OUTER_SLOPE[h % OUTER_SLOPE.size]
            intensity >= 0.18f -> SKIRT_EDGE[h % SKIRT_EDGE.size]
            else -> MIST_CREST[h % MIST_CREST.size]
        }
    }
}

internal data class ActiveDecodeSpan(
    val start: Int,
    val end: Int,
    val progress: Float,
)

/** Pre-allocated comet particle slot for zero-GC 60/120fps arcs from mountain crest to live text. */
@Stable
private class CometParticleSlot {
    var active: Boolean = false
    var ageSec: Float = 0f
    var lifeSec: Float = 0.55f
    var startXFrac: Float = 0.5f
    var startYOffsetPx: Float = 0f
    var arcLiftPx: Float = 44f
    var driftXPx: Float = 0f
    var targetJitterX: Float = 0f
    var targetJitterY: Float = 0f
    var sizeMul: Float = 1f
    var glyph: Char = '.'
}

@Stable
private class MutableDecodeSpan(
    val start: Int,
    val end: Int,
    var ageSec: Float = 0f,
    val durationSec: Float = 0.34f,
) {
    val progress: Float get() = (ageSec / durationSec).coerceIn(0f, 1f)
}

private const val COMET_POOL_SIZE = 72
private val STREAM_PARTICLE_GLYPHS = charArrayOf(
    '.', ':', '*', '+', '~', '#', '%', '=', '-', '^', '/', 'x',
)

/**
 * Self-contained physics simulation updated on `withFrameNanos`; read exclusively inside `Canvas` draw phase
 * so 60/120fps wave & particle rendering causes zero parent recompositions.
 */
@Stable
private class AsciiWaveSimulation {
    var phaseRad: Float = 0f
    var smoothedLevel: Float = 0.14f
    var shimmerTick: Int = 0
    var elapsedTotalMs: Float = 0f

    // Thinking collapse -> ember hold -> gentle fade out state
    var collapseScale: Float = 1f
    var stageAlpha: Float = 0f
    var thinkingElapsedSec: Float = 0f
    var lastMode: AsciiStageMode = AsciiStageMode.Idle

    // Streaming word/character queue & overlapping decode spans
    var targetText: String = ""
    var displayedText: String = ""
    val pendingChunks: ArrayDeque<String> = ArrayDeque()
    var chunkCooldownSec: Float = 0f
    val activeSpans: MutableList<MutableDecodeSpan> = mutableListOf()
    var burstBoost: Float = 0f

    val particles: Array<CometParticleSlot> = Array(COMET_POOL_SIZE) { CometParticleSlot() }
    var spawnAccumulator: Float = 0f
    private var rngState: Int = 0x5A17C3

    // Observed only by Canvas draw phase & lightweight text leaf
    var drawTick by mutableIntStateOf(0)
    var textRevision by mutableIntStateOf(0)
    private var lastTextTick: Int = -1

    private fun nextRand(): Float {
        var x = rngState
        x = x xor (x shl 13)
        x = x xor (x ushr 17)
        x = x xor (x shl 5)
        rngState = if (x == 0) 0x5A17C3 else x
        return ((rngState ushr 8) and 0xFFFFFF).toFloat() / 16777216f
    }

    fun syncIncomingText(incoming: String, mode: AsciiStageMode, holdMotion: Boolean) {
        if (incoming == targetText) return
        val oldTarget = targetText
        targetText = incoming

        if (holdMotion || incoming.isEmpty() || mode == AsciiStageMode.Idle) {
            pendingChunks.clear()
            activeSpans.clear()
            displayedText = incoming
            textRevision++
            return
        }

        val commonWithDisplayed = displayedText.commonPrefixWith(incoming).length
        val shouldStream = mode == AsciiStageMode.Listening || mode == AsciiStageMode.Speaking
        if (!shouldStream || incoming.length <= oldTarget.length) {
            // Finalized transcript in Thinking or retraction: keep settled prefix crisp and quickly reveal any tail.
            if (incoming.length > displayedText.length && commonWithDisplayed == displayedText.length) {
                val tail = incoming.substring(displayedText.length)
                pendingChunks.clear()
                val start = displayedText.length
                displayedText = incoming
                activeSpans.add(MutableDecodeSpan(start, incoming.length, ageSec = 0f, durationSec = 0.24f))
                spawnBurst(14)
            } else {
                pendingChunks.clear()
                activeSpans.clear()
                displayedText = incoming
            }
            textRevision++
            return
        }

        // Incremental growth: preserve already-queued progress if it matches the incoming prefix, else rebuild cleanly.
        val queuedFull = buildString {
            append(displayedText)
            pendingChunks.forEach { append(it) }
        }
        val commonWithQueued = queuedFull.commonPrefixWith(incoming).length
        if (commonWithQueued == queuedFull.length) {
            val freshDelta = incoming.substring(queuedFull.length)
            AsciiScrambleDecoder.tokenizeForStream(freshDelta).forEach { pendingChunks.addLast(it) }
        } else {
            displayedText = displayedText.substring(0, commonWithDisplayed)
            pendingChunks.clear()
            activeSpans.removeAll { it.start >= commonWithDisplayed }
            val freshDelta = incoming.substring(commonWithDisplayed)
            AsciiScrambleDecoder.tokenizeForStream(freshDelta).forEach { pendingChunks.addLast(it) }
            textRevision++
        }
        // Release the very first chunk immediately so particles and decode kick off on frame 1.
        if (pendingChunks.isNotEmpty() && chunkCooldownSec <= 0f) {
            releaseNextChunk()
        }
    }

    private fun releaseNextChunk() {
        val chunk = pendingChunks.removeFirstOrNull() ?: return
        val start = displayedText.length
        displayedText += chunk
        val end = displayedText.length
        val isCjk = chunk.any { AsciiScrambleDecoder.isCjkChar(it) }
        val decodeDur = if (isCjk) 0.30f else 0.36f
        activeSpans.add(MutableDecodeSpan(start, end, ageSec = 0f, durationSec = decodeDur))
        if (activeSpans.size > 6) activeSpans.removeAt(0)

        // Adaptive pacing: crisp word-by-word or char-by-char cadence that accelerates cleanly if ASR sends a long burst.
        val backlog = pendingChunks.size
        chunkCooldownSec = when {
            backlog > 10 -> 0.035f
            backlog > 5 -> 0.055f
            isCjk -> 0.070f
            else -> 0.115f
        }
        burstBoost = 1f
        spawnBurst(if (isCjk) 12 else 18)
        textRevision++
    }

    fun spawnBurst(count: Int, speed: Float = 1f) {
        repeat(count) {
            val slot = particles.firstOrNull { !it.active } ?: return
            slot.active = true
            slot.ageSec = 0f
            slot.lifeSec = (0.36f + nextRand() * 0.28f) / speed
            slot.startXFrac = 0.50f + (nextRand() - 0.5f) * 0.22f
            slot.startYOffsetPx = (nextRand() - 0.5f) * 12f
            slot.arcLiftPx = 28f + nextRand() * 54f
            slot.driftXPx = (nextRand() - 0.5f) * 40f
            slot.targetJitterX = (nextRand() - 0.5f) * 28f
            slot.targetJitterY = (nextRand() - 0.5f) * 14f
            slot.sizeMul = 0.72f + nextRand() * 0.68f
            val gIdx = (nextRand() * STREAM_PARTICLE_GLYPHS.size).toInt().coerceIn(0, STREAM_PARTICLE_GLYPHS.lastIndex)
            slot.glyph = STREAM_PARTICLE_GLYPHS[gIdx]
        }
    }

    fun snapForReducedMotion(mode: AsciiStageMode) {
        lastMode = mode
        pendingChunks.clear()
        activeSpans.clear()
        displayedText = targetText
        for (p in particles) p.active = false
        when (mode) {
            AsciiStageMode.Idle -> {
                smoothedLevel = 0f
                collapseScale = 0f
                stageAlpha = 0f
            }
            AsciiStageMode.Listening, AsciiStageMode.Speaking -> {
                smoothedLevel = 0.52f
                collapseScale = 1f
                stageAlpha = 1f
            }
            AsciiStageMode.Thinking -> {
                smoothedLevel = 0.24f
                collapseScale = 0.22f
                stageAlpha = 0.75f
            }
            AsciiStageMode.Muted -> {
                smoothedLevel = 0.10f
                collapseScale = 0.25f
                stageAlpha = 0.55f
            }
        }
        textRevision++
        drawTick++
    }

    fun step(dtSec: Float, mode: AsciiStageMode, rawLevel: Float) {
        if (mode != lastMode) {
            if (mode == AsciiStageMode.Thinking) {
                thinkingElapsedSec = 0f
                // Flush remaining queued chunks rapidly when recording stops so final copy is complete.
                if (pendingChunks.isNotEmpty()) {
                    val start = displayedText.length
                    while (pendingChunks.isNotEmpty()) displayedText += pendingChunks.removeFirst()
                    activeSpans.add(MutableDecodeSpan(start, displayedText.length, ageSec = 0f, durationSec = 0.22f))
                    textRevision++
                }
            }
            lastMode = mode
        }

        elapsedTotalMs += dtSec * 1000f
        phaseRad = (phaseRad + dtSec * 3.4f) % 628.318f
        shimmerTick = (elapsedTotalMs / 46f).toInt()
        burstBoost = (burstBoost - dtSec * 2.4f).coerceAtLeast(0f)

        // Advance word/char drop-in queue
        if (pendingChunks.isNotEmpty()) {
            chunkCooldownSec -= dtSec
            if (chunkCooldownSec <= 0f) {
                releaseNextChunk()
            }
        }

        // Advance active decode spans
        var hasDecoding = false
        val iter = activeSpans.iterator()
        while (iter.hasNext()) {
            val s = iter.next()
            s.ageSec += dtSec
            if (s.ageSec >= s.durationSec) {
                iter.remove()
                textRevision++
            } else {
                hasDecoding = true
            }
        }
        if (hasDecoding && shimmerTick != lastTextTick) {
            lastTextTick = shimmerTick
            textRevision++
        }

        // Mode-specific height collapse & fade envelopes (matching 7.5s..10.0s in tt-reference.mp4)
        when (mode) {
            AsciiStageMode.Idle -> {
                collapseScale += (0f - collapseScale) * (dtSec * 8f).coerceIn(0f, 1f)
                stageAlpha += (0f - stageAlpha) * (dtSec * 7f).coerceIn(0f, 1f)
            }
            AsciiStageMode.Listening, AsciiStageMode.Speaking -> {
                thinkingElapsedSec = 0f
                collapseScale += (1f - collapseScale) * (dtSec * 9f).coerceIn(0f, 1f)
                stageAlpha += (1f - stageAlpha) * (dtSec * 9f).coerceIn(0f, 1f)
            }
            AsciiStageMode.Thinking -> {
                thinkingElapsedSec += dtSec
                // 0..0.55s: collapse mountain into a low 1.5-row ember strip at bottom;
                // 0.55..1.65s: simmer gently; 1.65..2.35s: fade cleanly to 0 while transcript remains crisp.
                val targetCollapse = 0.17f
                collapseScale += (targetCollapse - collapseScale) * (dtSec * 6.5f).coerceIn(0f, 1f)
                val targetAlpha = when {
                    thinkingElapsedSec < 1.65f -> 0.88f
                    thinkingElapsedSec < 2.35f -> (1f - (thinkingElapsedSec - 1.65f) / 0.70f).coerceIn(0f, 1f) * 0.88f
                    else -> 0f
                }
                stageAlpha += (targetAlpha - stageAlpha) * (dtSec * 7f).coerceIn(0f, 1f)
            }
            AsciiStageMode.Muted -> {
                collapseScale += (0.20f - collapseScale) * (dtSec * 6f).coerceIn(0f, 1f)
                stageAlpha += (0.45f - stageAlpha) * (dtSec * 6f).coerceIn(0f, 1f)
            }
        }

        val clampedRaw = rawLevel.coerceIn(0f, 1f)
        val speechDrive = clampedRaw.pow(0.7f)
        val targetLvl = when (mode) {
            AsciiStageMode.Idle -> 0f
            AsciiStageMode.Listening -> (0.10f + speechDrive * 0.90f + burstBoost * 0.18f).coerceAtMost(1f)
            AsciiStageMode.Speaking -> (0.28f + clampedRaw * 0.72f).coerceIn(0.24f, 1f)
            AsciiStageMode.Thinking -> 0.34f + 0.08f * sin(phaseRad * 1.1f)
            AsciiStageMode.Muted -> 0.12f
        }
        val attack = if (targetLvl > smoothedLevel) 16f else 6.8f
        smoothedLevel += (targetLvl - smoothedLevel) * (dtSec * attack).coerceIn(0f, 1f)

        // Emit continuous subtle comet stream while actively listening/speaking + dense bursts on new words
        val emitRate = when (mode) {
            AsciiStageMode.Listening -> {
                val activeBoost = if (activeSpans.isNotEmpty() || pendingChunks.isNotEmpty()) 26f else 0f
                val voiceDrive = ((speechDrive - 0.08f).coerceAtLeast(0f) * 30f) + burstBoost * 24f
                val ambientWisp = if (clampedRaw > 0.03f) 5f else 0f
                (activeBoost + voiceDrive + ambientWisp).coerceAtMost(48f)
            }
            else -> 0f
        }
        spawnAccumulator += emitRate * dtSec
        while (spawnAccumulator >= 1f) {
            spawnAccumulator -= 1f
            spawnBurst(1, speed = 1f + speechDrive * 0.6f)
        }

        for (p in particles) {
            if (!p.active) continue
            p.ageSec += dtSec
            if (p.ageSec >= p.lifeSec) {
                p.active = false
            }
        }

        drawTick++
    }

    fun activeSpansSnapshot(): List<ActiveDecodeSpan> =
        activeSpans.map { ActiveDecodeSpan(it.start, it.end, it.progress) }
}

/**
 * High-fidelity voice stage matching `tt-reference.mp4` (Variant A ASCII default, Variant B Pixel switchable):
 * - Charcoal `#1E1E1E` large-radius card with hairline `#303033` rim.
 * - Large crisp white transcript (`19sp`), top-right minimal `● 0:02` / `● thinking` badge,
 *   bottom-right circular `#343436` button morphing `Mic -> Stop Square -> ... -> Mic`.
 * - Centered full-width dense ASCII (or square pixel) mountain rising from the bottom edge.
 * - Arched comet particle streams flying from the crest into each newly landing word/CJK character
 *   with soft defocus glow + scramble-to-sharp decode.
 */
@Composable
fun AsciiVoiceStage(
    mode: AsciiStageMode,
    level: () -> Float,
    text: String,
    placeholder: String,
    statusBadge: @Composable () -> Unit,
    trailingAction: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    leadingAction: (@Composable () -> Unit)? = null,
    secondaryHeaderLine: (@Composable () -> Unit)? = null,
    waveTintOverride: Color? = null,
    minHeight: Dp = 186.dp,
    variant: VoiceWaveVariant = VoiceWaveVariant.Ascii,
    useCharcoalSurface: Boolean = true,
    compact: Boolean = false,
) {
    val t = tint
    val reduce = rememberReducedMotion()
    val covered = LocalCovered.current
    val holdMotion = reduce || covered
    val density = LocalDensity.current

    val sim = remember { AsciiWaveSimulation() }
    // A hold capture supplies a new lambda when its amplitude changes. Keep the current sampler
    // without restarting the simulation on every recording frame.
    val latestLevel by rememberUpdatedState(level)
    LaunchedEffect(text, mode, holdMotion) {
        sim.syncIncomingText(text, mode, holdMotion)
    }

    var stageOriginInRoot by remember { mutableStateOf(Offset.Zero) }
    var textOriginInRoot by remember { mutableStateOf(Offset.Zero) }
    var cursorLocalInText by remember { mutableStateOf(Offset(28f, 22f)) }
    var activeWordBoundsLocal by remember { mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }

    LaunchedEffect(mode, holdMotion) {
        if (holdMotion) {
            sim.snapForReducedMotion(mode)
            return@LaunchedEffect
        }
        var lastNanos = 0L
        while (true) {
            withFrameNanos { now -> // ambient: 60/120Hz voice wave & comet particle simulation
                val dtSec = if (lastNanos == 0L) 0.016f else ((now - lastNanos) / 1e9f).coerceIn(0.001f, 0.05f)
                lastNanos = now
                val rawLvl = runCatching { latestLevel() }.getOrDefault(0f)
                sim.step(dtSec, mode, rawLvl)
            }
        }
    }

    val primaryTextColor = if (useCharcoalSurface) VoiceStagePalette.TextPrimary else t.label
    val placeholderColor = if (useCharcoalSurface) {
        if (mode == AsciiStageMode.Idle) VoiceStagePalette.TextPlaceholder else VoiceStagePalette.TextListeningPlaceholder
    } else t.secondaryLabel
    val scrambleColor = if (useCharcoalSurface) Color(0xFFDCDCE2) else t.secondaryLabel
    val baseWaveColor = waveTintOverride ?: if (useCharcoalSurface) VoiceStagePalette.WaveInk else t.label

    val monoSizePx = with(density) { 7.6.sp.toPx() }
    val particleGlyphSizePx = with(density) { 8.0.sp.toPx() }
    val textPaint = remember(monoSizePx) {
        AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.MONOSPACE
            textAlign = AndroidPaint.Align.CENTER
            textSize = monoSizePx
        }
    }
    val particleGlyphPaint = remember(particleGlyphSizePx) {
        AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.MONOSPACE
            textAlign = AndroidPaint.Align.CENTER
            textSize = particleGlyphSizePx
        }
    }
    val glowBlurPx = with(density) { 10.dp.toPx() }
    val impactGlowPaint = remember(glowBlurPx) {
        AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
            style = AndroidPaint.Style.FILL
            if (glowBlurPx > 0f) {
                maskFilter = BlurMaskFilter(glowBlurPx, BlurMaskFilter.Blur.NORMAL)
            }
        }
    }
    val glyphBuf = remember { CharArray(1) }

    val cardShape = RoundedCornerShape(VoiceStagePalette.CardCorner)
    val surfaceModifier = if (useCharcoalSurface && !compact) {
        Modifier
            .clip(cardShape)
            .background(VoiceStagePalette.CardBackground)
            .border(0.75.dp, VoiceStagePalette.CardBorder, cardShape)
    } else Modifier

    Box(
        modifier
            .fillMaxWidth()
            .then(surfaceModifier)
            .heightIn(min = minHeight)
            .onGloballyPositioned { stageOriginInRoot = it.positionInRoot() },
    ) {
        // Draw-phase only Canvas: reads `sim.drawTick` here so parent composables never recompose at 60/120Hz.
        Canvas(
            Modifier
                .matchParentSize()
                .clearAndSetSemantics {},
        ) {
            @Suppress("UNUSED_VARIABLE")
            val frame = sim.drawTick
            val w = size.width
            val h = size.height
            if (w <= 0f || h <= 0f) return@Canvas

            val overallAlpha = sim.stageAlpha.coerceIn(0f, 1f)
            val collapse = sim.collapseScale.coerceIn(0f, 1f)
            val curEnergy = sim.smoothedLevel
            val curPhase = sim.phaseRad
            val curTick = sim.shimmerTick

            val baseArgb = baseWaveColor.toArgb()
            val rChan = (baseArgb shr 16) and 0xFF
            val gChan = (baseArgb shr 8) and 0xFF
            val bChan = baseArgb and 0xFF

            val sidePadPx = 10.dp.toPx()
            val waveSpanW = (w - sidePadPx * 2f).coerceAtLeast(w * 0.80f)
            val waveCenterX = w * 0.50f
            val cellW = (if (variant == VoiceWaveVariant.Pixel) 5.0.dp else 4.5.dp).toPx().coerceAtLeast(3.6f)
            val cellH = (if (variant == VoiceWaveVariant.Pixel) 5.2.dp else 5.5.dp).toPx().coerceAtLeast(4.5f)
            val cols = (waveSpanW / cellW).toInt().coerceIn(36, 84)
            val maxRows = 11
            val maxWaveHeightPx = maxRows * cellH
            val bottomPadPx = (if (compact) 10.dp else 4.dp).toPx()
            val baseY = h - bottomPadPx

            // Soft radial clearance around the bottom-right primary circular button so glyphs never collide under it,
            // while keeping the mountain perfectly centered in the card.
            val btnCenterX = w - 39.dp.toPx()
            val btnCenterY = h - 39.dp.toPx()
            val btnClearRadius = 35.dp.toPx()

            val liveActiveMode = mode == AsciiStageMode.Listening || mode == AsciiStageMode.Speaking
            val thinkingEmberMode = mode == AsciiStageMode.Thinking

            if (overallAlpha > 0.01f) {
                drawIntoCanvas { canvas ->
                    val native = canvas.nativeCanvas
                    val halfCols = (cols - 1).coerceAtLeast(1) / 2f

                    for (c in 0 until cols) {
                        val u = (c - halfCols) / halfCols
                        val xPx = waveCenterX + u * (cols * cellW * 0.5f)
                        if (xPx < sidePadPx || xPx > w - sidePadPx) continue

                        val env = AsciiScrambleDecoder.mountainEnvelope(u, curEnergy, curPhase)
                        // Base row spans full card width (as in ref-keyframes row 0) and gracefully thins near the sides.
                        val edgeTaper = (1f - (abs(u) * 0.92f).let { it * it }).coerceIn(0.14f, 1f)
                        val scaledRows = when {
                            thinkingEmberMode -> {
                                // Collapses smoothly into a centered 1–2 row ember strip at the bottom.
                                val emberProfile = exp(-(u * u) / (2f * 0.50f * 0.50f))
                                (env * maxRows * collapse + emberProfile * 1.65f * (1f - collapse * 0.4f)).coerceIn(0f, maxRows.toFloat())
                            }
                            else -> {
                                val rawRows = env * maxRows * collapse
                                // Guarantee a delicate continuous base line across the card floor while listening/speaking.
                                val floorRows = if (liveActiveMode && curEnergy > 0.12f) (0.78f + 0.55f * edgeTaper) * collapse else 0f
                                max(rawRows, floorRows).coerceIn(0f, maxRows.toFloat())
                            }
                        }
                        val fullRows = scaledRows.toInt()
                        val topFrac = scaledRows - fullRows
                        val rowsToDraw = if (topFrac > 0.14f) min(maxRows, fullRows + 1) else fullRows

                        for (r in 0 until rowsToDraw) {
                            val yPx = baseY - r * cellH
                            val distBtn = hypot(xPx - btnCenterX, (yPx - cellH * 0.35f) - btnCenterY)
                            val btnMask = ((distBtn - btnClearRadius * 0.82f) / (btnClearRadius * 0.42f)).coerceIn(0f, 1f)
                            if (btnMask <= 0.03f) continue

                            val rowRatio = r.toFloat() / maxRows.toFloat()
                            val depthInCol = ((scaledRows - r) / max(1f, scaledRows)).coerceIn(0f, 1f)
                            val centerBoost = exp(-(u * u) / (2f * 0.44f * 0.44f))
                            val baseIntensity = (depthInCol * 0.62f + centerBoost * 0.38f) *
                                (if (r == fullRows) topFrac else 1f) *
                                (if (r == 0) (0.55f + 0.45f * edgeTaper) else 1f)
                            if (baseIntensity < 0.06f) continue

                            val alphaFloat = ((0.12f + 0.88f * baseIntensity) * (1f - 0.22f * rowRatio) * overallAlpha * btnMask)
                                .coerceIn(0f, 0.98f)
                            if (alphaFloat <= 0.02f) continue

                            if (variant == VoiceWaveVariant.Pixel) {
                                // Variant B: rounded square pixel grid scaled and lit by density.
                                val pxSide = (cellW * (0.42f + 0.46f * baseIntensity)).coerceIn(1.4.dp.toPx(), cellW * 0.88f)
                                val corner = pxSide * 0.24f
                                drawRoundRect(
                                    color = baseWaveColor.copy(alpha = alphaFloat),
                                    topLeft = Offset(xPx - pxSide / 2f, yPx - cellH * 0.55f - pxSide / 2f),
                                    size = Size(pxSide, pxSide),
                                    cornerRadius = CornerRadius(corner, corner),
                                )
                            } else {
                                textPaint.color = android.graphics.Color.argb(
                                    (alphaFloat * 255f).roundToInt().coerceIn(0, 255),
                                    rChan,
                                    gChan,
                                    bChan,
                                )
                                glyphBuf[0] = if (compact && (curEnergy <= 0.30f || thinkingEmberMode)) {
                                    '·'
                                } else {
                                    AsciiScrambleDecoder.glyphForIntensity(baseIntensity, c, r, curTick)
                                }
                                native.drawText(glyphBuf, 0, 1, xPx, yPx, textPaint)
                            }
                        }

                        // Subtle crest spray wisps hovering 1 row above the central mountain peak (signature detail in ref-keyframes).
                        if (liveActiveMode && abs(u) < 0.24f && fullRows >= 4 && fullRows + 1 < maxRows) {
                            val sprayHash = abs((c * 2654435761L xor (curTick * 19349663L)).toInt()) % 100
                            if (sprayHash < 28) {
                                val sy = baseY - (fullRows + 1) * cellH
                                val sa = (0.28f + 0.36f * (1f - abs(u) / 0.24f)) * overallAlpha
                                if (variant == VoiceWaveVariant.Pixel) {
                                    val sSide = cellW * 0.42f
                                    drawRoundRect(
                                        color = baseWaveColor.copy(alpha = sa),
                                        topLeft = Offset(xPx - sSide / 2f, sy - cellH * 0.5f),
                                        size = Size(sSide, sSide),
                                        cornerRadius = CornerRadius(sSide * 0.2f, sSide * 0.2f),
                                    )
                                } else {
                                    textPaint.color = android.graphics.Color.argb(
                                        (sa * 255f).roundToInt().coerceIn(0, 255),
                                        rChan,
                                        gChan,
                                        bChan,
                                    )
                                    glyphBuf[0] = if (sprayHash < 14) '.' else '-'
                                    native.drawText(glyphBuf, 0, 1, xPx, sy, textPaint)
                                }
                            }
                        }
                    }

                    // Compute live target anchor at the currently decoding word/character end
                    val targetX = ((textOriginInRoot.x - stageOriginInRoot.x) + cursorLocalInText.x)
                        .coerceIn(22.dp.toPx(), (w - 86.dp.toPx()).coerceAtLeast(32.dp.toPx()))
                    val targetY = ((textOriginInRoot.y - stageOriginInRoot.y) + cursorLocalInText.y)
                        .coerceIn(22.dp.toPx(), (h * 0.62f).coerceAtLeast(28.dp.toPx()))

                    // Soft impact defocus glow behind the active decoding word/character
                    val activeBounds = activeWordBoundsLocal
                    val spans = sim.activeSpans
                    if (activeBounds != null && spans.isNotEmpty() && liveActiveMode) {
                        val newestProgress = spans.last().progress
                        val glowStrength = (1f - newestProgress).coerceIn(0f, 1f)
                        if (glowStrength > 0.06f) {
                            val gx = (textOriginInRoot.x - stageOriginInRoot.x) + activeBounds.center.x
                            val gy = (textOriginInRoot.y - stageOriginInRoot.y) + activeBounds.center.y
                            val rx = (activeBounds.width * 0.58f).coerceIn(10.dp.toPx(), 64.dp.toPx())
                            val ry = (activeBounds.height * 0.52f).coerceIn(8.dp.toPx(), 20.dp.toPx())
                            impactGlowPaint.color = android.graphics.Color.argb(
                                (glowStrength * 0.24f * 255f).roundToInt().coerceIn(0, 255),
                                rChan,
                                gChan,
                                bChan,
                            )
                            native.drawOval(gx - rx, gy - ry, gx + rx, gy + ry, impactGlowPaint)
                        }
                    }

                    // Comet particle arcs flying from mountain crest into the live word/character landing point
                    val crestY = baseY - (curEnergy.coerceIn(0.24f, 0.95f) * maxWaveHeightPx * collapse * 0.72f)
                    for (p in sim.particles) {
                        if (!p.active) continue
                        val prog = (p.ageSec / p.lifeSec).coerceIn(0f, 1f)
                        val p0x = waveCenterX + (p.startXFrac - 0.5f) * (cols * cellW * 0.34f)
                        val p0y = crestY + p.startYOffsetPx
                        val endX = targetX + p.targetJitterX * (1f - prog * 0.45f)
                        val endY = targetY + p.targetJitterY * (1f - prog * 0.45f)
                        // High graceful upward-left/right arching control point (as in ref-keyframes 1 & 2)
                        val p1x = p0x * 0.42f + endX * 0.58f + p.driftXPx
                        val p1y = min(p0y, endY) - p.arcLiftPx * 0.55f

                        fun bezierAt(tVal: Float): Offset {
                            val inv = 1f - tVal
                            val bx = inv * inv * p0x + 2f * inv * tVal * p1x + tVal * tVal * endX
                            val by = inv * inv * p0y + 2f * inv * tVal * p1y + tVal * tVal * endY
                            return Offset(bx, by)
                        }

                        val head = bezierAt(prog)
                        val fadeIn = (prog / 0.14f).coerceIn(0f, 1f)
                        val fadeOut = ((1f - prog) / 0.18f).coerceIn(0f, 1f)
                        val alpha = (fadeIn * fadeOut * 0.92f * overallAlpha).coerceIn(0f, 0.95f)
                        if (alpha <= 0.03f) continue

                        // 4-segment tapered luminous comet tail following the exact curve tangent
                        var prevPt = head
                        val tailSteps = 4
                        val tailSpan = 0.095f
                        for (s in 1..tailSteps) {
                            val tBack = (prog - tailSpan * (s.toFloat() / tailSteps)).coerceAtLeast(0f)
                            val nextPt = bezierAt(tBack)
                            val segFrac = 1f - (s.toFloat() / (tailSteps + 0.5f))
                            drawLine(
                                color = baseWaveColor.copy(alpha = (alpha * 0.48f * segFrac * segFrac).coerceIn(0f, 0.65f)),
                                start = prevPt,
                                end = nextPt,
                                strokeWidth = (1.35.dp.toPx() * p.sizeMul * segFrac).coerceAtLeast(0.5f),
                                cap = StrokeCap.Round,
                            )
                            prevPt = nextPt
                        }

                        // Bright comet head (luminous micro-dot/glyph in A, crisp micro-square in B)
                        if (variant == VoiceWaveVariant.Pixel) {
                            val hs = (2.1.dp.toPx() * p.sizeMul).coerceIn(1.4.dp.toPx(), 3.6.dp.toPx())
                            drawRoundRect(
                                color = baseWaveColor.copy(alpha = alpha),
                                topLeft = Offset(head.x - hs / 2f, head.y - hs / 2f),
                                size = Size(hs, hs),
                                cornerRadius = CornerRadius(hs * 0.25f, hs * 0.25f),
                            )
                        } else {
                            val hr = (1.45.dp.toPx() * p.sizeMul).coerceIn(1.0.dp.toPx(), 2.4.dp.toPx())
                            drawCircle(
                                color = baseWaveColor.copy(alpha = alpha * 0.30f),
                                radius = hr * 2.1f,
                                center = head,
                            )
                            drawCircle(
                                color = baseWaveColor.copy(alpha = alpha),
                                radius = hr,
                                center = head,
                            )
                            if (prog > 0.68f) {
                                particleGlyphPaint.color = android.graphics.Color.argb(
                                    (alpha * 0.82f * 255f).roundToInt().coerceIn(0, 255),
                                    rChan,
                                    gChan,
                                    bChan,
                                )
                                glyphBuf[0] = STREAM_PARTICLE_GLYPHS[(curTick + p.glyph.code) % STREAM_PARTICLE_GLYPHS.size]
                                native.drawText(glyphBuf, 0, 1, head.x, head.y + 2.dp.toPx(), particleGlyphPaint)
                            }
                        }
                    }
                }
            }
        }

        // Foreground typography, top-right status badge, and bottom-right morphing circular action button.
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(min = minHeight)
                .padding(start = 20.dp, end = 14.dp, top = if (compact) 12.dp else 18.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        Modifier
                            .weight(1f)
                            .onGloballyPositioned { textOriginInRoot = it.positionInRoot() },
                    ) {
                        StageLiveTextLeaf(
                            sim = sim,
                            holdMotion = holdMotion,
                            rawText = text,
                            placeholder = placeholder,
                            primaryTextColor = primaryTextColor,
                            placeholderColor = placeholderColor,
                            scrambleColor = scrambleColor,
                            onCursorUpdated = { cur, box ->
                                cursorLocalInText = cur
                                activeWordBoundsLocal = box
                            },
                        )
                    }
                    Box(Modifier.padding(top = 4.dp, end = 6.dp)) {
                        statusBadge()
                    }
                }
                if (secondaryHeaderLine != null) {
                    secondaryHeaderLine()
                }
            }

            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(top = if (compact) 12.dp else 44.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                if (leadingAction != null) {
                    leadingAction()
                } else {
                    Spacer(Modifier.width(4.dp))
                }
                Spacer(Modifier.weight(1f))
                trailingAction()
            }
        }
    }
}

@Composable
private fun StageLiveTextLeaf(
    sim: AsciiWaveSimulation,
    holdMotion: Boolean,
    rawText: String,
    placeholder: String,
    primaryTextColor: Color,
    placeholderColor: Color,
    scrambleColor: Color,
    onCursorUpdated: (Offset, androidx.compose.ui.geometry.Rect?) -> Unit,
) {
    @Suppress("UNUSED_VARIABLE")
    val rev = sim.textRevision
    val shown = if (holdMotion) rawText else sim.displayedText
    val spans = if (holdMotion) emptyList() else sim.activeSpansSnapshot()
    if (shown.isBlank()) {
        BasicText(
            placeholder,
            onTextLayout = { layout ->
                updateCursorAndBoundsFromLayout(layout, placeholder.length, null, onCursorUpdated)
            },
            style = TextStyle(
                color = placeholderColor,
                fontSize = 19.sp,
                lineHeight = 26.sp,
                fontWeight = FontWeight.Normal,
            ),
        )
    } else {
        val decoded = AsciiScrambleDecoder.buildMultiSpanDecodedString(
            rawText = shown,
            activeSpans = spans,
            tickSeed = sim.shimmerTick,
            primaryColor = primaryTextColor,
            scrambleColor = scrambleColor,
        )
        val newestSpan = spans.lastOrNull()
        BasicText(
            text = decoded,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("ascii_voice_live_text"),
            onTextLayout = { layout ->
                updateCursorAndBoundsFromLayout(layout, decoded.length, newestSpan, onCursorUpdated)
            },
            style = TextStyle(
                color = primaryTextColor,
                fontSize = 16.sp,
                lineHeight = 22.sp,
                fontWeight = FontWeight.Normal,
            ),
        )
    }
}

private fun updateCursorAndBoundsFromLayout(
    layout: TextLayoutResult,
    textLength: Int,
    activeSpan: ActiveDecodeSpan?,
    onUpdate: (Offset, androidx.compose.ui.geometry.Rect?) -> Unit,
) {
    if (textLength <= 0) {
        onUpdate(Offset(18f, 18f), null)
        return
    }
    runCatching {
        val safeEnd = (textLength - 1).coerceAtLeast(0)
        val endRect = layout.getBoundingBox(safeEnd)
        if (activeSpan != null && activeSpan.start < textLength) {
            val sIdx = activeSpan.start.coerceIn(0, safeEnd)
            val eIdx = (activeSpan.end - 1).coerceIn(sIdx, safeEnd)
            val sRect = layout.getBoundingBox(sIdx)
            val eRect = layout.getBoundingBox(eIdx)
            val combined = if (abs(sRect.top - eRect.top) < sRect.height) {
                androidx.compose.ui.geometry.Rect(
                    left = min(sRect.left, eRect.left),
                    top = min(sRect.top, eRect.top),
                    right = max(sRect.right, eRect.right),
                    bottom = max(sRect.bottom, eRect.bottom),
                )
            } else {
                eRect
            }
            onUpdate(Offset(combined.center.x, combined.center.y), combined)
        } else {
            onUpdate(Offset(endRect.right + 4f, endRect.center.y), null)
        }
    }
}

@Composable
fun VoiceStageBadge(
    dotColor: Color,
    text: String,
    pulsing: Boolean = true,
    livePolite: Boolean = false,
    textColor: Color = VoiceStagePalette.BadgeText,
    modifier: Modifier = Modifier,
) {
    val reduce = rememberReducedMotion()
    val covered = LocalCovered.current
    val dotAlpha = if (!pulsing || reduce || covered) 1f else rememberInfiniteTransition(label = "stageBadgeDot")
        .animateFloat(
            initialValue = 0.34f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(820, easing = LinearEasing), RepeatMode.Reverse), // ambient: recording dot pulse
            label = "dotA",
        ).value

    Row(
        modifier.semantics(mergeDescendants = true) {
            if (livePolite) liveRegion = LiveRegionMode.Polite
        },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            Modifier
                .size(5.5.dp)
                .graphicsLayer { alpha = dotAlpha }
                .clip(CircleShape)
                .background(dotColor),
        )
        BasicText(
            text,
            style = TextStyle(
                color = textColor,
                fontSize = 13.sp,
                fontWeight = FontWeight.Normal,
                fontFeatureSettings = "tnum",
            ),
        )
    }
}

/** Backwards-compatible overload delegating to the 3-mode reference circular button (`Mic / Stop / Thinking`). */
@Composable
fun VoiceStageMorphButton(
    thinking: Boolean,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    groundColor: Color? = null,
    inkColor: Color? = null,
) {
    VoiceStageMorphButton(
        buttonMode = if (thinking) VoiceMorphButtonMode.Thinking else VoiceMorphButtonMode.Stop,
        label = label,
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        groundColor = groundColor,
        inkColor = inkColor,
    )
}

@Composable
fun VoiceStageMorphButton(
    buttonMode: VoiceMorphButtonMode,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    groundColor: Color? = null,
    inkColor: Color? = null,
) {
    val reduce = rememberReducedMotion()
    val covered = LocalCovered.current
    val source = remember { MutableInteractionSource() }
    val bg = groundColor ?: VoiceStagePalette.ButtonFill
    val fg = inkColor ?: VoiceStagePalette.ButtonIcon

    Box(
        modifier
            .size(52.dp)
            .clip(CircleShape)
            .clickable(source, null, enabled = enabled, role = Role.Button, onClickLabel = label, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(50.dp)
                .pressableScale(source, shape = CircleShape)
                .clip(CircleShape)
                .background(bg)
                .border(0.5.dp, VoiceStagePalette.ButtonBorder, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            AnimatedContent(
                targetState = buttonMode,
                transitionSpec = {
                    (fadeIn(Physics.quick()) + scaleIn(Physics.pop(), 0.72f)) togetherWith fadeOut(Physics.quick())
                },
                label = "stageMorphBtn",
            ) { state ->
                when (state) {
                    VoiceMorphButtonMode.Mic -> {
                        GlyphIcon(Glyph.Mic, fg, size = IconSize.regular, weight = IconStroke.regular)
                    }
                    VoiceMorphButtonMode.Stop -> {
                        // Crisp rounded white stop square matching the exact 20% diameter ratio in tt-reference.mp4
                        Box(
                            Modifier
                                .size(13.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(fg),
                        )
                    }
                    VoiceMorphButtonMode.Thinking -> {
                        ThreeDotsPulseIcon(color = fg, reduceMotion = reduce || covered)
                    }
                }
            }
        }
    }
}

@Composable
internal fun ThreeDotsPulseIcon(color: Color, reduceMotion: Boolean, modifier: Modifier = Modifier) {
    val phase = if (reduceMotion) null else rememberInfiniteTransition(label = "threeDots")
        .animateFloat(0f, 6.2832f, infiniteRepeatable(tween(1100, easing = LinearEasing)), label = "td") // ambient: thinking dots pulse
    Canvas(modifier.size(20.dp)) {
        val r = 1.9.dp.toPx()
        val cy = size.height / 2f
        val gap = 5.6.dp.toPx()
        val cx = size.width / 2f
        for (i in -1..1) {
            val a = if (phase == null) 0.75f else (0.36f + 0.60f * (0.5f + 0.5f * sin(phase.value - i * 1.05f)))
            drawCircle(color.copy(alpha = a.coerceIn(0.25f, 1f)), radius = r, center = Offset(cx + i * gap, cy))
        }
    }
}
