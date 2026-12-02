package dev.pocketagent.appui.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.pocketagent.appui.glass.LocalCovered
import dev.pocketagent.appui.glass.rememberReducedMotion
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Multi-state Grok-inspired dot-lattice modes sharing one unified 22-dot constellation with smooth
 * 3D morph transitions between states (verified via 60fps frame analysis in `loop/evidence/grok-thinking-1202/analysis.md`):
 *
 * - [Thinking]: default thinking state — 3D Fibonacci dot sphere turning steadily with travelling local cluster pulses.
 * - [Scanning]: searching / reading screen / inspecting — concentric disc lattice with a bold horizontal scan band sweeping vertically.
 * - [Working]: operating phone / executing tool steps — concentric disc lattice where most dots dim and 3–4 dark dots chase along an orbital path.
 * - [Summarizing]: synthesizing / drafting final answer — 3D sphere with rhythmic radial core gather-and-release pulses (~0.60s).
 * - [Spinning]: retained variable-speed Rubik-like layered 3D rotation (available as a distinct state, never the default thinking state).
 * - [Waiting]: waiting for the owner / slow network — stationary sphere with a calm slow breathe.
 * - [Done]: completed — still, crisp 3D dot sphere.
 */
enum class DotMode {
    /** Default thinking state: 3D dot sphere rotating smoothly with localized cluster pulse waves. */
    Thinking,
    /** Searching / looking at screen / reading content: concentric disc with a vertical barcode-like scan band. */
    Scanning,
    /** Executing a phone action / tool step: concentric disc with 3–4 bright-dark dots chasing along a path. */
    Working,
    /** Summarizing / writing the answer: 3D dot sphere pulsing inward/outward from the core (~0.60s). */
    Summarizing,
    /** Retained variable-speed Rubik-style layered 3D rotation state (not the default thinking mode). */
    Spinning,
    /** Waiting for the owner: stationary sphere breathing gently. */
    Waiting,
    /** Finished: still 3D sphere at rest, zero motion. */
    Done,
}

/**
 * Maps a live step/tool status label to the appropriate multi-state Grok dot animation:
 * - Search / screen inspection / reading -> [DotMode.Scanning] (horizontal scan band)
 * - Summarizing / drafting answer -> [DotMode.Summarizing] (core cluster pulse)
 * - Other active phone/tool actions -> [DotMode.Working] (orbital path chase)
 */
internal fun dotModeForStep(label: String?): DotMode {
    val s = label?.trim()?.lowercase().orEmpty()
    if (s.isEmpty()) return DotMode.Thinking
    val isSummarizing =
        s.contains("总结") || s.contains("汇总") || s.contains("整理") || s.contains("撰写") ||
            s.contains("回复") || s.contains("归纳") || s.contains("summariz") || s.contains("draft") ||
            s.contains("compos") || s.contains("reply") || s.contains("writing")
    if (isSummarizing) return DotMode.Summarizing

    val isScanning =
        s.contains("搜索") || s.contains("查找") || s.contains("检索") || s.contains("查看") ||
            s.contains("看屏") || s.contains("读屏") || s.contains("读取") || s.contains("检查") ||
            s.contains("扫描") || s.contains("截屏") || s.contains("识别") || s.contains("浏览") ||
            s.contains("search") || s.contains("look") || s.contains("read") || s.contains("inspect") ||
            s.contains("scan") || s.contains("check") || s.contains("screen") || s.contains("find")
    if (isScanning) return DotMode.Scanning

    return DotMode.Working
}

/**
 * Grok-style multi-state dot-sphere indicator:
 * - Same 22 dots morph smoothly (380ms 3D fold transition) when switching between states.
 * - Strictly **zero heap allocation in the draw phase** via pre-allocated flat [DotFrameBuffer].
 * - Reads animation clocks only inside the `Canvas` draw lambda so parent composables never recompose at 60/120fps.
 * - Under `reducedMotion`: rotates very slowly (18s/turn) with all pulses/scans/chases disabled; under `LocalCovered` or [DotMode.Done]: completely static.
 */
@Composable
internal fun ThinkingDots(
    color: Color,
    modifier: Modifier = Modifier,
    size: Dp = 18.dp,
    mode: DotMode = DotMode.Thinking,
) {
    val reduced = rememberReducedMotion()
    val covered = LocalCovered.current
    val staticFrozen = covered || mode == DotMode.Done

    // Track previous mode for smooth 380ms 3D morph transitions without hard snaps.
    var settledMode by remember { mutableStateOf(mode) }
    var fromMode by remember { mutableStateOf(mode) }
    val morph = remember { Animatable(1f) }
    LaunchedEffect(mode, reduced, covered) {
        if (mode == settledMode) return@LaunchedEffect
        fromMode = settledMode
        settledMode = mode
        if (reduced || covered) {
            morph.snapTo(1f)
        } else {
            morph.snapTo(0f)
            morph.animateTo(1f, tween(durationMillis = 380, easing = FastOutSlowInEasing))
        }
    }

    // Continuous ambient clock via rememberInfiniteTransition (exempt from ComposeTestRule waitForIdle stalls).
    // When reducedMotion is enabled, slow gentle rotation (18s/loop) with zero pulse/scan/chase.
    val loopMs = if (reduced) DotSphere.REDUCED_LOOP_MS else DotSphere.LOOP_MS
    val activeClock = if (staticFrozen || (reduced && mode == DotMode.Waiting)) {
        null
    } else {
        rememberInfiniteTransition(label = "grokSphere").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(loopMs, easing = LinearEasing), RepeatMode.Restart), // ambient: continuous dot-sphere clock
            label = "t",
        )
    }

    // Pre-allocated flat draw buffers (zero allocations per frame).
    val outBuf = remember { DotFrameBuffer(DotSphere.N) }
    val tmpFrom = remember { DotFrameBuffer(DotSphere.N) }
    val tmpTo = remember { DotFrameBuffer(DotSphere.N) }

    Canvas(modifier.size(size)) {
        val half = this.size.minDimension / 2f
        val baseDot = half * 0.132f
        val reach = half - baseDot * 1.45f
        val t = activeClock?.value ?: 0f
        val blend = morph.value
        val curFrom = fromMode
        val curTo = settledMode

        if (staticFrozen) {
            DotSphere.fillFrame(DotMode.Done, 0f, reducedMotion = false, out = outBuf)
        } else if (reduced) {
            DotSphere.fillFrame(curTo, t, reducedMotion = true, out = outBuf)
        } else if (blend >= 0.999f || curFrom == curTo) {
            DotSphere.fillFrame(curTo, t, reducedMotion = false, out = outBuf)
        } else {
            DotSphere.fillBlendedFrame(curFrom, curTo, blend, t, tmpFrom, tmpTo, outBuf)
        }

        val cx = center.x
        val cy = center.y
        val baseAlpha = color.alpha
        val order = outBuf.order
        val xs = outBuf.xs
        val ys = outBuf.ys
        val alphas = outBuf.alphas
        val scales = outBuf.scales
        for (k in 0 until DotSphere.N) {
            val idx = order[k]
            val a = (alphas[idx] * baseAlpha).coerceIn(0f, 1f)
            if (a <= 0.01f) continue
            drawCircle(
                color = color.copy(alpha = a),
                radius = baseDot * scales[idx],
                center = Offset(cx + xs[idx] * reach, cy + ys[idx] * reach),
            )
        }
    }
}

/** Pre-allocated flat struct-of-arrays buffer eliminating per-frame allocations in `Canvas` draw phase. */
internal class DotFrameBuffer(val capacity: Int = DotSphere.N) {
    val xs = FloatArray(capacity)
    val ys = FloatArray(capacity)
    val depths = FloatArray(capacity)
    val alphas = FloatArray(capacity)
    val scales = FloatArray(capacity)
    val order = IntArray(capacity) { it }
}

/**
 * Pure deterministic math engine for the 22-dot multi-state Grok sphere & concentric disc lattice.
 * Exposed outside Compose for fast, thorough JVM unit tests.
 */
internal object DotSphere {
    const val N = 22
    /** Master seamless loop period (12s): every mode's cycle divides 12s evenly, guaranteeing zero seam at t=0/1. */
    const val LOOP_MS = 12_000
    /** Slow calm rotation period used when `reducedMotion` is enabled (zero pulses). */
    const val REDUCED_LOOP_MS = 18_000

    private const val TWO_PI = (2.0 * PI).toFloat()
    private const val GOLDEN = 2.3999632f
    private const val TILT = 0.36f // leans top pole gently toward the viewer

    class Dot(val x: Float, val y: Float, val depth: Float, val alpha: Float, val scale: Float)

    // 1. Precomputed 3D Fibonacci sphere coordinates (22 evenly distributed points on unit sphere)
    private val sx0 = FloatArray(N)
    private val sy0 = FloatArray(N)
    private val sz0 = FloatArray(N)

    // 2. Precomputed concentric disc lattice (1 center + 7 inner ring + 14 outer ring = 22 dots)
    //    Ordered along a smooth orbital spiral so chase paths flow naturally around the ring.
    private val dx0 = FloatArray(N)
    private val dy0 = FloatArray(N)
    private val dAngle = FloatArray(N)
    private val dRing = IntArray(N) // 0 = center, 1 = inner (7), 2 = outer (14)

    init {
        for (i in 0 until N) {
            val y = 1f - 2f * (i + 0.5f) / N
            val r = sqrt((1f - y * y).coerceAtLeast(0f))
            val a = i * GOLDEN
            sx0[i] = r * cos(a)
            sy0[i] = y
            sz0[i] = r * sin(a)
        }

        // Index 0: center dot
        dx0[0] = 0f
        dy0[0] = 0f
        dAngle[0] = 0f
        dRing[0] = 0

        // Indices 1..7: inner ring (7 dots, r = 0.45)
        for (k in 0 until 7) {
            val idx = 1 + k
            val ang = (k.toFloat() / 7f) * TWO_PI - (PI / 2.0).toFloat()
            dx0[idx] = 0.45f * cos(ang)
            dy0[idx] = 0.45f * sin(ang)
            dAngle[idx] = (ang + TWO_PI) % TWO_PI
            dRing[idx] = 1
        }

        // Indices 8..21: outer ring (14 dots, r = 0.88)
        for (k in 0 until 14) {
            val idx = 8 + k
            val ang = ((k + 0.5f) / 14f) * TWO_PI - (PI / 2.0).toFloat()
            dx0[idx] = 0.88f * cos(ang)
            dy0[idx] = 0.88f * sin(ang)
            dAngle[idx] = (ang + TWO_PI) % TWO_PI
            dRing[idx] = 2
        }
    }

    /** Allocates a sorted snapshot list for unit tests; production draw uses zero-alloc [fillFrame] / [fillBlendedFrame]. */
    fun frame(mode: DotMode, t: Float, reducedMotion: Boolean = false): List<Dot> {
        val buf = DotFrameBuffer(N)
        fillFrame(mode, t, reducedMotion, buf)
        val out = ArrayList<Dot>(N)
        for (k in 0 until N) {
            val i = buf.order[k]
            out.add(Dot(buf.xs[i], buf.ys[i], buf.depths[i], buf.alphas[i], buf.scales[i]))
        }
        return out
    }

    /** Smooth 3D transition morphing between [fromMode] and [toMode] at `blend in [0..1]`, zero heap allocations. */
    fun fillBlendedFrame(
        fromMode: DotMode,
        toMode: DotMode,
        blend: Float,
        t: Float,
        tmpFrom: DotFrameBuffer,
        tmpTo: DotFrameBuffer,
        out: DotFrameBuffer,
    ) {
        val b = blend.coerceIn(0f, 1f)
        fillFrame(fromMode, t, reducedMotion = false, out = tmpFrom)
        fillFrame(toMode, t, reducedMotion = false, out = tmpTo)

        // Subtle mid-transition 3D fold twist matching Grok's ~380ms mode-switch fold
        val twist = sin(b * PI.toFloat()) * 0.38f
        val ct = cos(twist)
        val st = sin(twist)

        for (i in 0 until N) {
            val lx = tmpFrom.xs[i] + (tmpTo.xs[i] - tmpFrom.xs[i]) * b
            val ly = tmpFrom.ys[i] + (tmpTo.ys[i] - tmpFrom.ys[i]) * b
            val lz = tmpFrom.depths[i] + (tmpTo.depths[i] - tmpFrom.depths[i]) * b

            // Rotate slightly in XZ during the mid-morph so dots swing cleanly in 3D space
            val rx = lx * ct + lz * st
            val rz = -lx * st + lz * ct
            val r2 = rx * rx + ly * ly
            val clampScale = if (r2 > 0.999f) 0.999f / sqrt(r2) else 1f

            out.xs[i] = rx * clampScale
            out.ys[i] = ly * clampScale
            out.depths[i] = rz.coerceIn(-1f, 1f)
            out.alphas[i] = (tmpFrom.alphas[i] + (tmpTo.alphas[i] - tmpFrom.alphas[i]) * b).coerceIn(0.08f, 1f)
            out.scales[i] = (tmpFrom.scales[i] + (tmpTo.scales[i] - tmpFrom.scales[i]) * b).coerceIn(0.35f, 1.55f)
            out.order[i] = i
        }
        sortOrderByDepth(out)
    }

    /** Writes one complete frame into pre-allocated [out] with zero heap allocations. */
    fun fillFrame(mode: DotMode, t: Float, reducedMotion: Boolean, out: DotFrameBuffer) {
        val u = ((t % 1f) + 1f) % 1f
        if (reducedMotion) {
            fillReducedMotionFrame(mode, u, out)
            return
        }
        when (mode) {
            DotMode.Thinking -> fillThinkingSphere(u, out)
            DotMode.Scanning -> fillScanningDisc(u, out)
            DotMode.Working -> fillWorkingChaseDisc(u, out)
            DotMode.Summarizing -> fillSummarizingPulseSphere(u, out)
            DotMode.Spinning -> fillSpinningLayeredSphere(u, out)
            DotMode.Waiting -> fillWaitingSphere(u, out)
            DotMode.Done -> fillDoneSphere(out)
        }
        sortOrderByDepth(out)
    }

    /** Reduced motion: gentle constant-speed 3D rotation (1 turn per 18s loop), strictly NO pulses/scans/flashes. */
    private fun fillReducedMotionFrame(mode: DotMode, u: Float, out: DotFrameBuffer) {
        val spin = if (mode == DotMode.Done || mode == DotMode.Waiting) 0f else TWO_PI * u
        val cs = cos(spin)
        val sn = sin(spin)
        val ct = cos(TILT)
        val st = sin(TILT)
        for (i in 0 until N) {
            val x0 = sx0[i]
            val y0 = sy0[i]
            val z0 = sz0[i]
            val x1 = x0 * cs + z0 * sn
            val z1 = -x0 * sn + z0 * cs
            val y2 = y0 * ct - z1 * st
            val z2 = y0 * st + z1 * ct
            val near = (z2 + 1f) * 0.5f
            out.xs[i] = x1
            out.ys[i] = y2
            out.depths[i] = z2
            out.alphas[i] = 0.16f + 0.52f * near
            out.scales[i] = 0.48f + 0.52f * near
            out.order[i] = i
        }
        sortOrderByDepth(out)
    }

    /**
     * Default Grok Thinking state:
     * - Steady 3D Fibonacci sphere rotation (3 turns / 12s = 4s per revolution).
     * - Localized travelling cluster wave (~0.75s cadence, 16 beats / 12s) sweeping across the front hemisphere:
     *   a compact patch of neighboring dots swells dark together, then relaxes cleanly (never flooding > N/2).
     */
    private fun fillThinkingSphere(u: Float, out: DotFrameBuffer) {
        val spin = TWO_PI * 3f * u
        val cs = cos(spin)
        val sn = sin(spin)
        val ct = cos(TILT)
        val st = sin(TILT)

        // Travelling wave epicenter on the front hemisphere + periodic swell envelope (~0.75s = 16 cycles / 12s)
        val waveAngle = TWO_PI * 4f * u
        val waveLat = 0.42f * sin(TWO_PI * 3f * u)
        val wx = cos(waveAngle) * cos(waveLat) * 0.65f
        val wy = sin(waveLat) * 0.65f
        val wz = 0.72f
        val wNorm = sqrt(wx * wx + wy * wy + wz * wz).coerceAtLeast(1e-4f)
        val wnx = wx / wNorm
        val wny = wy / wNorm
        val wnz = wz / wNorm

        // Rhythmic pulse beat (16 beats in 12s = 0.75s per pulse wave, matching Grok's 0.5–1.0s cadence)
        val beatRaw = 0.5f + 0.5f * sin(TWO_PI * 16f * u)
        val beatEnvelope = 0.48f + 0.52f * beatRaw

        for (i in 0 until N) {
            val x0 = sx0[i]
            val y0 = sy0[i]
            val z0 = sz0[i]
            val x1 = x0 * cs + z0 * sn
            val z1 = -x0 * sn + z0 * cs
            val y2 = y0 * ct - z1 * st
            val z2 = y0 * st + z1 * ct

            val near = ((z2 + 1f) * 0.5f).coerceIn(0f, 1f)
            // Dot product against wave cluster epicenter: ~4-6 neighboring front dots flare dark together
            val align = (x1 * wnx + y2 * wny + z2 * wnz).coerceIn(-1f, 1f)
            val cluster = if (align > 0.18f) {
                val k = (align - 0.18f) / 0.82f
                k * k
            } else {
                0f
            }
            val flare = (cluster * beatEnvelope * (0.25f + 0.75f * near)).coerceIn(0f, 1f)

            out.xs[i] = x1
            out.ys[i] = y2
            out.depths[i] = z2
            out.alphas[i] = ((0.14f + 0.44f * near) * (1f - flare) + 0.98f * flare).coerceIn(0f, 1f)
            out.scales[i] = (0.46f + 0.54f * near) * (1f + 0.46f * flare)
            out.order[i] = i
        }
    }

    /**
     * Grok Scanning state (Search / Read screen / Inspect):
     * - Concentric 1+7+14 disc lattice holds steady shape.
     * - A bold horizontal scan bar of large dark dots sweeps smoothly top <-> bottom (12 sweeps / 12s = 1.0s period),
     *   leaving non-scanned dots calm pale grey.
     */
    private fun fillScanningDisc(u: Float, out: DotFrameBuffer) {
        val scanY = sin(TWO_PI * 12f * u) * 0.88f
        val subtleRot = 0.04f * sin(TWO_PI * 6f * u)
        val cr = cos(subtleRot)
        val sr = sin(subtleRot)

        for (i in 0 until N) {
            val bx = dx0[i] * cr - dy0[i] * sr
            val by = dx0[i] * sr + dy0[i] * cr
            val dy = abs(by - scanY)
            val band = exp(-(dy * dy) / (2f * 0.175f * 0.175f))
            val isInner = dRing[i] <= 1
            val baseAlpha = if (isInner) 0.28f else 0.20f
            val baseScale = if (isInner) 0.72f else 0.60f

            out.xs[i] = bx
            out.ys[i] = by
            out.depths[i] = band * 0.8f - 0.2f
            out.alphas[i] = (baseAlpha + 0.74f * band).coerceIn(0f, 0.98f)
            out.scales[i] = baseScale + 0.62f * band
            out.order[i] = i
        }
    }

    /**
     * Grok Working / Orbital Chase state (Operating phone / Executing tool actions):
     * - Stable concentric 1+7+14 disc lattice; most dots stay light grey.
     * - A tight spotlight of 3–4 dark dots glides continuously around the rings (9 orbits / 12s = 1.33s/orbit),
     *   reproducing Grok's airy path-chase look (`darkPx` distinctly lower than Thinking).
     */
    private fun fillWorkingChaseDisc(u: Float, out: DotFrameBuffer) {
        val chaseAngle = (TWO_PI * 9f * u) % TWO_PI
        // Radial focus gently weaves between outer and inner ring (3 cycles / 12s)
        val targetR = 0.66f + 0.20f * sin(TWO_PI * 3f * u)
        val hx = targetR * cos(chaseAngle)
        val hy = targetR * sin(chaseAngle)
        // Secondary faint trailing spot slightly behind the head for organic comet continuity
        val tailAngle = chaseAngle - 0.58f
        val tx = targetR * cos(tailAngle)
        val ty = targetR * sin(tailAngle)

        for (i in 0 until N) {
            val bx = dx0[i]
            val by = dy0[i]
            val dHead2 = (bx - hx) * (bx - hx) + (by - hy) * (by - hy)
            val dTail2 = (bx - tx) * (bx - tx) + (by - ty) * (by - ty)
            val headGlow = exp(-dHead2 / (2f * 0.21f * 0.21f))
            val tailGlow = 0.48f * exp(-dTail2 / (2f * 0.20f * 0.20f))
            val spark = maxOf(headGlow, tailGlow).coerceIn(0f, 1f)

            val baseAlpha = if (dRing[i] <= 1) 0.22f else 0.16f
            val baseScale = if (dRing[i] <= 1) 0.68f else 0.58f

            out.xs[i] = bx
            out.ys[i] = by
            out.depths[i] = spark * 0.8f - 0.2f
            out.alphas[i] = (baseAlpha + 0.74f * spark).coerceIn(0f, 0.96f)
            out.scales[i] = baseScale + 0.54f * spark
            out.order[i] = i
        }
    }

    /**
     * Grok Summarizing state (Synthesizing / Writing response):
     * - 3D sphere turning gently (2 turns / 12s) with a rhythmic radial core pulse every 0.60s (20 beats / 12s,
     *   matching Grok's measured 0.583s `Summarizing` period).
     * - Core dots gather slightly inward and swell dark together, then release outward.
     */
    private fun fillSummarizingPulseSphere(u: Float, out: DotFrameBuffer) {
        val spin = TWO_PI * 2f * u
        val cs = cos(spin)
        val sn = sin(spin)
        val ct = cos(TILT)
        val st = sin(TILT)

        // 20 beats in 12s = 0.60s period
        val beatPhase = (u * 20f) % 1f
        val pulseWave = sin(beatPhase * PI.toFloat())
        val pulseSharp = pulseWave * pulseWave

        for (i in 0 until N) {
            val x0 = sx0[i]
            val y0 = sy0[i]
            val z0 = sz0[i]
            val x1 = x0 * cs + z0 * sn
            val z1 = -x0 * sn + z0 * cs
            val y2 = y0 * ct - z1 * st
            val z2 = y0 * st + z1 * ct

            val near = ((z2 + 1f) * 0.5f).coerceIn(0f, 1f)
            val rad2d = sqrt((x1 * x1 + y2 * y2).coerceAtLeast(0f))
            // Strong core-to-rim radial cluster swell matching Grok Summarizing frames
            val coreWeight = exp(-(rad2d * rad2d) / (2f * 0.56f * 0.56f))
            val swell = (coreWeight * pulseSharp * (0.62f + 0.38f * near)).coerceIn(0f, 1f)
            val gather = 1f - 0.14f * pulseSharp * coreWeight

            out.xs[i] = x1 * gather
            out.ys[i] = y2 * gather
            out.depths[i] = z2
            out.alphas[i] = ((0.16f + 0.38f * near) * (1f - swell) + 0.98f * swell).coerceIn(0f, 1f)
            out.scales[i] = (0.48f + 0.48f * near) * (1f + 0.54f * swell)
            out.order[i] = i
        }
    }

    /**
     * Retained variable-speed Rubik-like layered 3D rotation state (not the default thinking state):
     * - Same 22 spherical dots partitioned into 3 latitude layers (top / equator / bottom).
     * - Variable-speed ease-in-out turns with wind-up, fast snap rotation, and soft lock-in (8 turns / 12s = 1.5s/turn).
     */
    private fun fillSpinningLayeredSphere(u: Float, out: DotFrameBuffer) {
        val ct = cos(TILT)
        val st = sin(TILT)
        // Base global spin: 2 full revolutions per 12s
        val globalSpin = TWO_PI * 2f * u
        // 8 rhythmic variable-speed Rubik twists per 12s (1.5s per twist)
        val stepFloat = u * 8f
        val stepIdx = stepFloat.toInt()
        val frac = stepFloat - stepIdx
        // Smooth variable-speed S-curve (slow build -> brisk mid twist -> crisp settle)
        val eased = frac * frac * frac * (frac * (frac * 6f - 15f) + 10f)
        val activeLayer = stepIdx % 3 // cycles top / equator / bottom layers
        val twistAngle = (PI * 0.5).toFloat() * eased

        for (i in 0 until N) {
            val x0 = sx0[i]
            val y0 = sy0[i]
            val z0 = sz0[i]
            val layer = when {
                y0 > 0.30f -> 0
                y0 < -0.30f -> 2
                else -> 1
            }
            val dir = if (layer == 1) -1f else 1f
            val localAngle = globalSpin + if (layer == activeLayer) twistAngle * dir else 0f
            val cs = cos(localAngle)
            val sn = sin(localAngle)

            val x1 = x0 * cs + z0 * sn
            val z1 = -x0 * sn + z0 * cs
            val y2 = y0 * ct - z1 * st
            val z2 = y0 * st + z1 * ct
            val near = ((z2 + 1f) * 0.5f).coerceIn(0f, 1f)
            val activeBoost = if (layer == activeLayer) sin(frac * PI.toFloat()) * 0.35f * near else 0f

            out.xs[i] = x1
            out.ys[i] = y2
            out.depths[i] = z2
            out.alphas[i] = (0.16f + 0.54f * near + activeBoost).coerceIn(0f, 0.98f)
            out.scales[i] = (0.46f + 0.56f * near) * (1f + 0.24f * activeBoost)
            out.order[i] = i
        }
    }

    /** Waiting state: sphere stays stationary (no rotation) with a gentle 2.0s breathing cadence (6 cycles / 12s). */
    private fun fillWaitingSphere(u: Float, out: DotFrameBuffer) {
        val ct = cos(TILT)
        val st = sin(TILT)
        val breathe = 0.72f + 0.28f * sin(TWO_PI * 6f * u)
        for (i in 0 until N) {
            val x0 = sx0[i]
            val y0 = sy0[i]
            val z0 = sz0[i]
            val y2 = y0 * ct - z0 * st
            val z2 = y0 * st + z0 * ct
            val near = ((z2 + 1f) * 0.5f).coerceIn(0f, 1f)
            out.xs[i] = x0
            out.ys[i] = y2
            out.depths[i] = z2
            out.alphas[i] = (0.14f + 0.44f * near) * breathe
            out.scales[i] = 0.46f + 0.54f * near
            out.order[i] = i
        }
    }

    /** Completed state: still crisp 3D dot sphere at rest. */
    private fun fillDoneSphere(out: DotFrameBuffer) {
        val ct = cos(TILT)
        val st = sin(TILT)
        for (i in 0 until N) {
            val x0 = sx0[i]
            val y0 = sy0[i]
            val z0 = sz0[i]
            val y2 = y0 * ct - z0 * st
            val z2 = y0 * st + z0 * ct
            val near = ((z2 + 1f) * 0.5f).coerceIn(0f, 1f)
            out.xs[i] = x0
            out.ys[i] = y2
            out.depths[i] = z2
            out.alphas[i] = 0.16f + 0.52f * near
            out.scales[i] = 0.46f + 0.54f * near
            out.order[i] = i
        }
    }

    /** In-place insertion sort of `out.order` by ascending depth (back-to-front painter's order, zero allocations). */
    private fun sortOrderByDepth(out: DotFrameBuffer) {
        val order = out.order
        val depths = out.depths
        for (i in 1 until N) {
            val keyIdx = order[i]
            val keyDepth = depths[keyIdx]
            var j = i - 1
            while (j >= 0 && depths[order[j]] > keyDepth) {
                order[j + 1] = order[j]
                j--
            }
            order[j + 1] = keyIdx
        }
    }
}
