package dev.pocketagent.appui.ui

import android.graphics.Paint as AndroidPaint
import android.graphics.Typeface
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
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
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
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
import dev.pocketagent.appui.glass.pressableScale
import dev.pocketagent.appui.glass.rememberReducedMotion
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Visual mode of the Variant A ASCII voice stage, matching the reference animation:
 * - [Listening]: active mountain wave + upward particle stream flying into the text cursor + `• 0:01` timer.
 * - [Thinking]: low simmering ASCII ember ridge + `• thinking` badge + `•••` button while finalizing recognition or reasoning.
 * - [Speaking]: luminous assistant-paced ASCII wave pulsing with TTS playback amplitude.
 * - [Muted]: quiet flat horizon line.
 */
enum class AsciiStageMode {
    Listening,
    Thinking,
    Speaking,
    Muted,
}

/**
 * Pure deterministic scramble-decode text builder (testable on JVM without Compose clock).
 *
 * Characters settled before [settledPrefixLen] render cleanly in [primaryColor].
 * Characters in `[settledPrefixLen, rawText.length)` decode left-to-right according to [revealProgress] (`0f..1f`):
 * characters just arriving spin through [SCRAMBLE_GLYPHS] in [scrambleColor] before locking into place.
 */
internal object AsciiScrambleDecoder {
    private val SCRAMBLE_GLYPHS = charArrayOf(
        '#', '%', '&', '@', '+', '=', '*', '?', ':', '~', '/', '\\', 'x', 'z', '0', '8', '$',
    )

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
        val lockedInTail = (tailLen * revealProgress.coerceIn(0f, 1f)).toInt().coerceIn(0, tailLen)
        val cleanEnd = clampedPrefix + lockedInTail
        return buildAnnotatedString {
            if (cleanEnd > 0) {
                withStyle(SpanStyle(color = primaryColor)) {
                    append(rawText.substring(0, cleanEnd))
                }
            }
            for (idx in cleanEnd until rawText.length) {
                val ch = rawText[idx]
                if (ch.isWhitespace()) {
                    append(ch)
                } else {
                    val localFrac = ((revealProgress * tailLen) - (idx - clampedPrefix)).coerceIn(0f, 1f)
                    if (localFrac > 0.72f) {
                        withStyle(SpanStyle(color = primaryColor.copy(alpha = 0.65f + 0.35f * localFrac))) {
                            append(ch)
                        }
                    } else {
                        val h = abs((idx * 73856093) xor (tickSeed * 19349663) xor ch.code)
                        val glyph = SCRAMBLE_GLYPHS[h % SCRAMBLE_GLYPHS.size]
                        withStyle(
                            SpanStyle(
                                color = scrambleColor.copy(alpha = (0.38f + 0.45f * localFrac).coerceIn(0.25f, 0.88f)),
                                fontFamily = FontFamily.Monospace,
                            ),
                        ) {
                            append(glyph)
                        }
                    }
                }
            }
        }
    }

    /** Computes the normalized height `[0f..1f]` of the ASCII mountain at normalized x `u in [-1f, 1f]`. */
    fun mountainEnvelope(u: Float, energy: Float, phaseRad: Float): Float {
        val clampedEnergy = energy.coerceIn(0.05f, 1f)
        val sigma = 0.34f + 0.14f * clampedEnergy
        val central = exp(-(u * u) / (2f * sigma * sigma))
        val leftShoulder = 0.42f * exp(-((u + 0.28f) * (u + 0.28f)) / 0.045f) * (0.6f + 0.4f * sin(phaseRad * 1.7f + 1.1f))
        val rightShoulder = 0.38f * exp(-((u - 0.26f) * (u - 0.26f)) / 0.042f) * (0.6f + 0.4f * cos(phaseRad * 1.35f + 0.4f))
        val ripple = 0.86f + 0.14f * sin(phaseRad * 2.4f + u * 7.5f) * cos(phaseRad * 1.6f - u * 4.2f)
        val skirtFade = (1f - abs(u).coerceIn(0f, 1f)).let { it * it * (3f - 2f * it) }
        return ((central * 0.82f + leftShoulder + rightShoulder) * ripple * clampedEnergy * skirtFade).coerceIn(0f, 1f)
    }

    /** Picks an ASCII character matching visual density `intensity in [0f..1f]` with deterministic spatial shimmer. */
    fun glyphForIntensity(intensity: Float, col: Int, row: Int, tick: Int): Char {
        val h = abs((col * 73856093) xor (row * 19349663) xor (tick * 83492791))
        return when {
            intensity >= 0.78f -> DENSE_CORE[h % DENSE_CORE.size]
            intensity >= 0.54f -> MID_CORE[h % MID_CORE.size]
            intensity >= 0.30f -> MID_SLOPE[h % MID_SLOPE.size]
            else -> MIST_CREST[h % MIST_CREST.size]
        }
    }

    private val DENSE_CORE = charArrayOf('@', '#', '%', 'W', 'M', 'B', '8', '&', '$')
    private val MID_CORE = charArrayOf('0', 'Q', 'O', 'Z', 'X', 'K', 'H', 'U', 'A', 'm', 'w')
    private val MID_SLOPE = charArrayOf('+', '=', '*', '?', '!', 'x', 'c', 'v', 'n', 'r', 's', 'o')
    private val MIST_CREST = charArrayOf(':', ';', '~', '-', '.', ',', '/', '\\', '|', '(', ')', '[', ']', '{', '}')
}

/** Pre-allocated particle slot for zero-GC 120Hz upward ASCII stream. */
@Stable
private class AsciiParticleSlot {
    var active: Boolean = false
    var ageSec: Float = 0f
    var lifeSec: Float = 0.65f
    var startXFrac: Float = 0.5f
    var startYOffsetPx: Float = 0f
    var arcLiftPx: Float = 24f
    var driftXPx: Float = 0f
    var glyph: Char = '+'
}

private const val PARTICLE_POOL_SIZE = 34
private val STREAM_PARTICLE_GLYPHS = charArrayOf(
    '+', '*', ':', '.', '~', '#', '%', '=', '?', '/', 'x', ';', '-', '^',
)

/**
 * Variant A full-stage ASCII wave + upward arcing particle stream + scramble-decoded text region.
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
    minHeight: Dp = 132.dp,
) {
    val t = tint
    val reduce = rememberReducedMotion()
    val density = LocalDensity.current

    var previousText by remember { mutableStateOf(text) }
    var settledPrefixLen by remember { mutableIntStateOf(text.length) }
    var decodeAgeMs by remember { mutableLongStateOf(360L) }
    var burstBoost by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(text) {
        if (text != previousText) {
            if (text.length > previousText.length && mode == AsciiStageMode.Listening && !reduce) {
                val commonPrefix = previousText.commonPrefixWith(text).length
                settledPrefixLen = commonPrefix
                decodeAgeMs = 0L
                burstBoost = 1f
            } else {
                settledPrefixLen = text.length
                decodeAgeMs = 360L
            }
            previousText = text
        }
    }

    var stageOriginInRoot by remember { mutableStateOf(Offset.Zero) }
    var textOriginInRoot by remember { mutableStateOf(Offset.Zero) }
    var cursorLocalInText by remember { mutableStateOf(Offset(28f, 18f)) }

    var phaseRad by remember { mutableFloatStateOf(0f) }
    var smoothedLevel by remember { mutableFloatStateOf(0.18f) }
    var shimmerTick by remember { mutableIntStateOf(0) }
    val particles = remember { Array(PARTICLE_POOL_SIZE) { AsciiParticleSlot() } }
    var spawnAccumulator by remember { mutableFloatStateOf(0f) }
    var rngState by remember { mutableIntStateOf(0x5A17C3) }

    fun nextRandFloat(): Float {
        var x = rngState
        x = x xor (x shl 13)
        x = x xor (x ushr 17)
        x = x xor (x shl 5)
        rngState = if (x == 0) 0x5A17C3 else x
        return ((rngState ushr 8) and 0xFFFFFF).toFloat() / 16777216f
    }

    LaunchedEffect(mode, reduce) {
        if (reduce) {
            smoothedLevel = when (mode) {
                AsciiStageMode.Listening, AsciiStageMode.Speaking -> 0.42f
                AsciiStageMode.Thinking -> 0.22f
                AsciiStageMode.Muted -> 0.08f
            }
            decodeAgeMs = 360L
            return@LaunchedEffect
        }
        var lastNanos = 0L
        var elapsedTotalMs = 0f
        while (true) {
            withFrameNanos { now -> // ambient: 120Hz ASCII wave & particle physics clock
                val dtSec = if (lastNanos == 0L) 0.016f else ((now - lastNanos) / 1e9f).coerceIn(0.001f, 0.06f)
                lastNanos = now
                elapsedTotalMs += dtSec * 1000f
                phaseRad = (phaseRad + dtSec * 3.1f) % 628.318f
                shimmerTick = (elapsedTotalMs / 55f).toInt()

                if (decodeAgeMs < 360L) {
                    decodeAgeMs = (decodeAgeMs + (dtSec * 1000f).roundToInt()).coerceAtMost(360L)
                }
                burstBoost = (burstBoost - dtSec * 2.2f).coerceAtLeast(0f)

                val rawLvl = runCatching { level() }.getOrDefault(0f).coerceIn(0f, 1f)
                val targetLvl = when (mode) {
                    AsciiStageMode.Listening -> (0.20f + rawLvl * 0.80f + burstBoost * 0.22f).coerceIn(0.18f, 1f)
                    AsciiStageMode.Speaking -> (0.24f + rawLvl * 0.76f).coerceIn(0.22f, 1f)
                    AsciiStageMode.Thinking -> 0.21f + 0.05f * sin(phaseRad * 0.8f)
                    AsciiStageMode.Muted -> 0.07f
                }
                val attack = if (targetLvl > smoothedLevel) 14f else 6.5f
                smoothedLevel += (targetLvl - smoothedLevel) * (dtSec * attack).coerceIn(0f, 1f)

                val emitRate = when (mode) {
                    AsciiStageMode.Listening -> {
                        val voiceDrive = ((rawLvl - 0.05f).coerceAtLeast(0f) * 30f) + (burstBoost * 26f)
                        val ambientWisp = if (rawLvl > 0.015f) 4.5f else 0f
                        (voiceDrive + ambientWisp).coerceAtMost(38f)
                    }
                    else -> 0f
                }
                spawnAccumulator += emitRate * dtSec
                while (spawnAccumulator >= 1f) {
                    spawnAccumulator -= 1f
                    val slot = particles.firstOrNull { !it.active } ?: break
                    slot.active = true
                    slot.ageSec = 0f
                    slot.lifeSec = 0.52f + nextRandFloat() * 0.34f
                    slot.startXFrac = 0.5f + (nextRandFloat() - 0.5f) * 0.26f
                    slot.startYOffsetPx = (nextRandFloat() - 0.5f) * 10f
                    slot.arcLiftPx = 22f + nextRandFloat() * 36f
                    slot.driftXPx = (nextRandFloat() - 0.5f) * 26f
                    val gIdx = (nextRandFloat() * STREAM_PARTICLE_GLYPHS.size).toInt()
                        .coerceIn(0, STREAM_PARTICLE_GLYPHS.lastIndex)
                    slot.glyph = STREAM_PARTICLE_GLYPHS[gIdx]
                }

                for (p in particles) {
                    if (!p.active) continue
                    p.ageSec += dtSec
                    if (p.ageSec >= p.lifeSec) {
                        p.active = false
                    }
                }
            }
        }
    }

    val revealProgress = if (reduce) 1f else (decodeAgeMs / 340f).coerceIn(0f, 1f)
    val baseWaveColor = waveTintOverride ?: t.label
    val monoSizePx = with(density) { 8.5.sp.toPx() }
    val particleSizePx = with(density) { 9.5.sp.toPx() }
    val textPaint = remember(monoSizePx) {
        AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.MONOSPACE
            textAlign = AndroidPaint.Align.CENTER
            textSize = monoSizePx
        }
    }
    val particlePaint = remember(particleSizePx) {
        AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.MONOSPACE
            textAlign = AndroidPaint.Align.CENTER
            textSize = particleSizePx
        }
    }
    val glyphBuf = remember { CharArray(1) }

    Box(
        modifier
            .fillMaxWidth()
            .heightIn(min = minHeight)
            .onGloballyPositioned { stageOriginInRoot = it.positionInRoot() },
    ) {
        Canvas(
            Modifier
                .matchParentSize()
                .clearAndSetSemantics {},
        ) {
            val w = size.width
            val h = size.height
            if (w <= 0f || h <= 0f) return@Canvas

            val rightClearance = 52.dp.toPx()
            val waveSpanW = (w - rightClearance * 0.45f).coerceAtLeast(w * 0.65f)
            val waveCenterX = waveSpanW * 0.52f
            val cellW = 5.2.dp.toPx().coerceAtLeast(4f)
            val cellH = 6.6.dp.toPx().coerceAtLeast(5f)
            val cols = ((waveSpanW * 0.86f) / cellW).toInt().coerceIn(24, 58)
            val rows = 8
            val maxWaveHeightPx = rows * cellH
            val bottomPadPx = 5.dp.toPx()
            val baseY = h - bottomPadPx

            val curEnergy = smoothedLevel
            val curPhase = phaseRad
            val curTick = shimmerTick
            val baseArgb = baseWaveColor.toArgb()
            val rChan = (baseArgb shr 16) and 0xFF
            val gChan = (baseArgb shr 8) and 0xFF
            val bChan = baseArgb and 0xFF

            drawIntoCanvas { canvas ->
                val native = canvas.nativeCanvas
                val halfCols = (cols - 1).coerceAtLeast(1) / 2f

                for (c in 0 until cols) {
                    val u = (c - halfCols) / halfCols
                    val env = AsciiScrambleDecoder.mountainEnvelope(u, curEnergy, curPhase)
                    val colHeightRows = (env * rows).coerceIn(0f, rows.toFloat())
                    val activeRows = colHeightRows.toInt()
                    val topFrac = colHeightRows - activeRows
                    val xPx = waveCenterX + u * (cols * cellW * 0.5f)
                    if (xPx < 4f || xPx > w - 4f) continue

                    val totalRowsToDraw = if (topFrac > 0.18f) min(rows, activeRows + 1) else activeRows
                    for (r in 0 until totalRowsToDraw) {
                        val rowRatioFromBottom = r.toFloat() / rows.toFloat()
                        val depthInMountain = ((colHeightRows - r) / max(1f, colHeightRows)).coerceIn(0f, 1f)
                        val centerBoost = (1f - abs(u)).coerceIn(0f, 1f)
                        val intensity = (depthInMountain * 0.72f + centerBoost * 0.28f) *
                            (if (r == activeRows) topFrac else 1f)
                        if (intensity < 0.09f) continue

                        val alphaFloat = (0.14f + 0.82f * intensity * (1f - 0.35f * rowRatioFromBottom))
                            .coerceIn(0.08f, 0.95f)
                        textPaint.color = android.graphics.Color.argb(
                            (alphaFloat * 255f).roundToInt().coerceIn(0, 255),
                            rChan,
                            gChan,
                            bChan,
                        )
                        glyphBuf[0] = AsciiScrambleDecoder.glyphForIntensity(intensity, c, r, curTick)
                        val yPx = baseY - r * cellH
                        native.drawText(glyphBuf, 0, 1, xPx, yPx, textPaint)
                    }
                }

                val targetX = ((textOriginInRoot.x - stageOriginInRoot.x) + cursorLocalInText.x)
                    .coerceIn(18.dp.toPx(), (w - rightClearance - 8.dp.toPx()).coerceAtLeast(24.dp.toPx()))
                val targetY = ((textOriginInRoot.y - stageOriginInRoot.y) + cursorLocalInText.y)
                    .coerceIn(16.dp.toPx(), (h * 0.55f).coerceAtLeast(24.dp.toPx()))

                val crestY = baseY - (curEnergy.coerceIn(0.2f, 0.9f) * maxWaveHeightPx * 0.78f)
                for (p in particles) {
                    if (!p.active) continue
                    val prog = (p.ageSec / p.lifeSec).coerceIn(0f, 1f)
                    val inv = 1f - prog
                    val p0x = waveCenterX + (p.startXFrac - 0.5f) * (cols * cellW * 0.65f)
                    val p0y = crestY + p.startYOffsetPx
                    val p1x = p0x * 0.45f + targetX * 0.55f + p.driftXPx
                    val p1y = min(p0y, targetY) - p.arcLiftPx * 0.45f

                    val px = inv * inv * p0x + 2f * inv * prog * p1x + prog * prog * targetX
                    val py = inv * inv * p0y + 2f * inv * prog * p1y + prog * prog * targetY

                    val fadeIn = (prog / 0.18f).coerceIn(0f, 1f)
                    val fadeOut = ((1f - prog) / 0.24f).coerceIn(0f, 1f)
                    val alpha = (fadeIn * fadeOut * 0.86f).coerceIn(0f, 0.9f)
                    if (alpha <= 0.03f) continue

                    particlePaint.color = android.graphics.Color.argb(
                        (alpha * 255f).roundToInt().coerceIn(0, 255),
                        rChan,
                        gChan,
                        bChan,
                    )
                    glyphBuf[0] = if (prog > 0.75f) STREAM_PARTICLE_GLYPHS[(curTick + p.glyph.code) % STREAM_PARTICLE_GLYPHS.size] else p.glyph
                    native.drawText(glyphBuf, 0, 1, px, py, particlePaint)
                }
            }
        }

        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(min = minHeight)
                .padding(start = 14.dp, end = 8.dp, top = 12.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        Modifier
                            .weight(1f)
                            .padding(top = 2.dp)
                            .onGloballyPositioned { textOriginInRoot = it.positionInRoot() },
                    ) {
                        if (text.isBlank()) {
                            BasicText(
                                placeholder,
                                onTextLayout = { layout ->
                                    updateCursorFromLayout(layout, placeholder.length) { cursorLocalInText = it }
                                },
                                style = TextStyle(
                                    color = t.secondaryLabel,
                                    fontSize = IosType.body,
                                    lineHeight = IosType.body * 1.32f,
                                    fontWeight = FontWeight.Normal,
                                ),
                            )
                        } else {
                            val decoded = AsciiScrambleDecoder.buildDecodedAnnotatedString(
                                rawText = text,
                                settledPrefixLen = settledPrefixLen,
                                revealProgress = revealProgress,
                                tickSeed = shimmerTick,
                                primaryColor = t.label,
                                scrambleColor = t.secondaryLabel,
                            )
                            BasicText(
                                text = decoded,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("ascii_voice_live_text"),
                                onTextLayout = { layout ->
                                    updateCursorFromLayout(layout, decoded.length) { cursorLocalInText = it }
                                },
                                style = TextStyle(
                                    color = t.label,
                                    fontSize = IosType.body,
                                    lineHeight = IosType.body * 1.32f,
                                    fontWeight = FontWeight.Normal,
                                ),
                            )
                        }
                    }
                    Box(Modifier.padding(top = 3.dp, end = 6.dp)) {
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
                    .padding(top = 28.dp),
                verticalAlignment = Alignment.CenterVertically,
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

private fun updateCursorFromLayout(
    layout: TextLayoutResult,
    textLength: Int,
    onUpdate: (Offset) -> Unit,
) {
    if (textLength <= 0) {
        onUpdate(Offset(12f, 16f))
        return
    }
    runCatching {
        val safeIdx = (textLength - 1).coerceAtLeast(0)
        val rect = layout.getBoundingBox(safeIdx)
        onUpdate(Offset(rect.right + 4f, rect.center.y))
    }
}

@Composable
fun VoiceStageBadge(
    dotColor: Color,
    text: String,
    pulsing: Boolean = true,
    livePolite: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val t = tint
    val reduce = rememberReducedMotion()
    val dotAlpha = if (!pulsing || reduce) 1f else rememberInfiniteTransition(label = "stageBadgeDot")
        .animateFloat(
            initialValue = 0.32f,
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
                .size(6.dp)
                .graphicsLayer { alpha = dotAlpha }
                .clip(CircleShape)
                .background(dotColor),
        )
        BasicText(
            text,
            style = TextStyle(
                color = t.secondaryLabel,
                fontSize = IosType.footnote,
                fontWeight = FontWeight.Medium,
                fontFeatureSettings = "tnum",
            ),
        )
    }
}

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
    val t = tint
    val reduce = rememberReducedMotion()
    val source = remember { MutableInteractionSource() }
    val bg = groundColor ?: t.tertiaryFill
    val fg = inkColor ?: t.label

    Box(
        modifier
            .size(Space.x4)
            .clip(CircleShape)
            .clickable(source, null, enabled = enabled, role = Role.Button, onClickLabel = label, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(40.dp)
                .pressableScale(source, shape = CircleShape)
                .clip(CircleShape)
                .background(bg),
            contentAlignment = Alignment.Center,
        ) {
            AnimatedContent(
                targetState = thinking,
                transitionSpec = {
                    (fadeIn(Physics.quick()) + scaleIn(Physics.pop(), 0.72f)) togetherWith fadeOut(Physics.quick())
                },
                label = "stageMorphBtn",
            ) { isThinking ->
                if (isThinking) {
                    ThreeDotsPulseIcon(color = fg, reduceMotion = reduce)
                } else {
                    GlyphIcon(Glyph.Stop, fg, size = 16.dp, weight = IconStroke.bold)
                }
            }
        }
    }
}

@Composable
internal fun ThreeDotsPulseIcon(color: Color, reduceMotion: Boolean, modifier: Modifier = Modifier) {
    val phase = if (reduceMotion) null else rememberInfiniteTransition(label = "threeDots")
        .animateFloat(0f, 6.2832f, infiniteRepeatable(tween(1100, easing = LinearEasing)), label = "td") // ambient: thinking dots pulse
    Canvas(modifier.size(18.dp)) {
        val r = 1.8.dp.toPx()
        val cy = size.height / 2f
        val gap = 5.2.dp.toPx()
        val cx = size.width / 2f
        for (i in -1..1) {
            val a = if (phase == null) 0.75f else (0.38f + 0.58f * (0.5f + 0.5f * sin(phase.value - i * 1.1f)))
            drawCircle(color.copy(alpha = a.coerceIn(0.25f, 1f)), radius = r, center = Offset(cx + i * gap, cy))
        }
    }
}
