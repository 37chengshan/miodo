package dev.pocketagent.appui.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.pocketagent.appui.glass.LocalCovered
import dev.pocketagent.appui.glass.rememberReducedMotion
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** What the dot-matrix cube is doing; each state moves with its own cadence (Grok reference). */
enum class DotMode {
    /** The model is thinking: brisk variable-speed Rubik-like multi-axis slice twists. */
    Thinking,
    /** A step is under way (or waiting on a slow model): steadier variable-speed cube turns. */
    Working,
    /** Waiting for the owner's explicit decision: stops turning and breathes gently. */
    Waiting,
    /** Finished: the 3D dot matrix at rest, no motion. */
    Done,
}

/**
 * Grok-inspired 3D dot-matrix indicator: keeps the clean monochrome dot-matrix silhouette while
 * driving the dots as a 3×3×3 Rubik-like cube with variable-speed slice twists (brief wind-up,
 * brisk mid-twist acceleration, soft critically-damped snap into alignment) rather than random
 * blinking.
 *
 * Pure draw-phase animation (clock read only inside Canvas, pre-allocated scratch buffer for
 * zero per-frame allocations/recompositions). Stops completely when [LocalCovered], reduced motion,
 * or [DotMode.Done] is active.
 */
@Composable
internal fun ThinkingDots(color: Color, modifier: Modifier = Modifier, size: Dp = 18.dp, mode: DotMode = DotMode.Thinking) {
    val reduced = rememberReducedMotion()
    val covered = LocalCovered.current
    val animate = !reduced && !covered && mode != DotMode.Done
    val clock = if (!animate) null else rememberInfiniteTransition(label = "cube").animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(DotSphere.LOOP_MS, easing = LinearEasing), RepeatMode.Restart),
        label = "t", // ambient: continuous phase clock read only inside Canvas
    )
    val scratch = remember { DotSphere.allocateScratch() }
    Canvas(modifier.size(size)) {
        val half = this.size.minDimension / 2f
        val dot = half * 0.118f // crisp monochrome dots with breathing room between lattice points
        val reach = half - dot
        val t = clock?.value
        val m = if (t == null) DotMode.Done else mode
        DotSphere.fillFrame(m, t ?: 0f, scratch)
        for (i in scratch.indices) {
            val d = scratch[i]
            drawCircle(
                color = color.copy(alpha = (d.alpha * color.alpha).coerceIn(0f, 1f)),
                radius = dot * d.scale,
                center = Offset(center.x + d.x * reach, center.y + d.y * reach),
            )
        }
    }
}

/**
 * Pure 3D dot-matrix Rubik-like rotation model kept out of Compose so unit tests can verify
 * bounds, variable-speed acceleration/deceleration, slice stagger, and seamless looping.
 */
internal object DotSphere {
    /** Outer shell of a 3×3×3 cube lattice (27 - 1 core = 26 dots). */
    const val N = 26

    /** Full 4-beat seamless cycle (1.2 s per beat in Thinking, 2.4 s per beat in Working). */
    const val LOOP_MS = 4_800

    private const val HALF_PI = (PI / 2.0).toFloat()
    private val NORM = 1f / sqrt(3f) // corner (±1, ±1, ±1) sits on unit sphere radius 1.0
    private const val VIEW_RX = 0.44f // ~25° pitch so top + front + side faces read clearly
    private const val VIEW_RY = 0.38f // ~22° yaw for classic isometric cube silhouette
    private val COS_VRX = cos(VIEW_RX)
    private val SIN_VRX = sin(VIEW_RX)
    private val COS_VRY = cos(VIEW_RY)
    private val SIN_VRY = sin(VIEW_RY)
    private const val PERSP_STRENGTH = 0.18f // mild perspective; max factor = 1.0 at z = +1

    class Dot(var x: Float, var y: Float, var depth: Float, var alpha: Float, var scale: Float)

    private data class LatticePoint(
        val ix: Int,
        val iy: Int,
        val iz: Int,
        val x: Float,
        val y: Float,
        val z: Float,
    )

    private val points: Array<LatticePoint> = buildList(N) {
        for (ix in -1..1) {
            for (iy in -1..1) {
                for (iz in -1..1) {
                    if (ix != 0 || iy != 0 || iz != 0) {
                        add(LatticePoint(ix, iy, iz, ix * NORM, iy * NORM, iz * NORM))
                    }
                }
            }
        }
    }.toTypedArray()

    /** Axis enum values: 0 = Y (horizontal twist), 1 = X (vertical flip), 2 = Z (face roll). */
    private data class Beat(val axis: Int, val dir: Float)

    private val thinkingBeats = arrayOf(
        Beat(axis = 0, dir = 1f),
        Beat(axis = 1, dir = 1f),
        Beat(axis = 2, dir = 1f),
        Beat(axis = 0, dir = -1f),
    )

    private val workingBeats = arrayOf(
        Beat(axis = 0, dir = 1f),
        Beat(axis = 1, dir = 1f),
    )

    fun allocateScratch(): Array<Dot> = Array(N) { Dot(0f, 0f, 0f, 0f, 0f) }

    /**
     * Variable-speed Rubik twist curve on [0, 1]:
     *  - 0.00..0.08: brief wind-up hold
     *  - 0.08..0.88: steep quintic S-curve (slow launch -> brisk mid-twist -> smooth snap-in)
     *  - 0.88..1.00: crisp settle at 90° lattice alignment with zero overshoot
     */
    internal fun rubikEase(u: Float): Float {
        val c = u.coerceIn(0f, 1f)
        if (c <= 0.08f) return 0f
        if (c >= 0.88f) return 1f
        val s = (c - 0.08f) / 0.80f
        return if (s < 0.5f) {
            16f * s * s * s * s * s
        } else {
            val inv = -2f * s + 2f
            1f - (inv * inv * inv * inv * inv) / 2f
        }
    }

    /** Normalized instantaneous speed (0..1) of [rubikEase], peaking smoothly at mid-twist. */
    private fun rubikVelocity(u: Float): Float {
        val c = u.coerceIn(0f, 1f)
        if (c <= 0.08f || c >= 0.88f) return 0f
        val s = (c - 0.08f) / 0.80f
        val d = if (s < 0.5f) 2f * s else 2f * (1f - s)
        return d * d * d * d
    }

    /** Computes one frame into [out] (zero allocations), sorted back-to-front by depth. */
    fun fillFrame(mode: DotMode, t: Float, out: Array<Dot>) {
        val wrappedT = ((t % 1f) + 1f) % 1f
        val beats = when (mode) {
            DotMode.Thinking -> thinkingBeats
            DotMode.Working -> workingBeats
            else -> null
        }
        val beatIndex: Int
        val localBeatT: Float
        if (beats != null) {
            val scaled = wrappedT * beats.size
            beatIndex = scaled.toInt().coerceIn(0, beats.lastIndex)
            localBeatT = scaled - beatIndex
        } else {
            beatIndex = 0
            localBeatT = 0f
        }
        val beat = beats?.get(beatIndex)
        val breathe = if (mode == DotMode.Waiting) 0.76f + 0.24f * sin(2.0 * PI * 2.0 * wrappedT).toFloat() else 1f
        val staggerStep = if (mode == DotMode.Thinking) 0.09f else 0.07f
        val layerSpan = 1f - 2f * staggerStep // 0.82 for Thinking, 0.86 for Working
        val velGlow = when (mode) {
            DotMode.Thinking -> 0.10f
            DotMode.Working -> 0.05f
            else -> 0f
        }

        for (i in 0 until N) {
            val p = points[i]
            var rx = p.x
            var ry = p.y
            var rz = p.z
            var vel = 0f

            if (beat != null) {
                val layer = when (beat.axis) {
                    0 -> p.iy
                    1 -> p.ix
                    else -> p.iz
                }
                // Leading layer initiates the 90° twist; middle and trailing slices follow and click into place together.
                val lag = (1 - layer) * staggerStep
                val layerU = ((localBeatT - lag) / layerSpan).coerceIn(0f, 1f)
                val angle = rubikEase(layerU) * HALF_PI * beat.dir
                vel = rubikVelocity(layerU)
                val ca = cos(angle)
                val sa = sin(angle)
                when (beat.axis) {
                    0 -> { // Y-axis twist
                        val nx = rx * ca + rz * sa
                        val nz = -rx * sa + rz * ca
                        rx = nx; rz = nz
                    }
                    1 -> { // X-axis flip
                        val ny = ry * ca - rz * sa
                        val nz = ry * sa + rz * ca
                        ry = ny; rz = nz
                    }
                    else -> { // Z-axis roll
                        val nx = rx * ca - ry * sa
                        val ny = rx * sa + ry * ca
                        rx = nx; ry = ny
                    }
                }
            }

            // Fixed isometric viewing angle: yaw (Y) then pitch (X).
            val yx = rx * COS_VRY + rz * SIN_VRY
            val yz = -rx * SIN_VRY + rz * COS_VRY
            val vy = ry * COS_VRX - yz * SIN_VRX
            val vz = ry * SIN_VRX + yz * COS_VRX

            // Subtle perspective projection scaled so max radius remains <= 1.0.
            val persp = (1f - PERSP_STRENGTH) / (1f - PERSP_STRENGTH * vz)
            val px = yx * persp
            val py = vy * persp

            val near = ((vz + 1f) * 0.5f).coerceIn(0f, 1f)
            val alpha = ((0.18f + 0.68f * near) + velGlow * vel * near).coerceIn(0f, 0.96f) * breathe
            val scale = (0.50f + 0.52f * near) * (1f + 0.08f * vel * near)

            val slot = out[i]
            slot.x = px
            slot.y = py
            slot.depth = vz
            slot.alpha = alpha
            slot.scale = scale
        }

        // Insertion sort back-to-front by depth (with deterministic x/y tie-breaker so t=0 and t=1 match identically).
        for (i in 1 until N) {
            val key = out[i]
            var j = i - 1
            while (j >= 0 && compareDot(out[j], key) > 0) {
                out[j + 1] = out[j]
                j--
            }
            out[j + 1] = key
        }
    }

    private fun compareDot(a: Dot, b: Dot): Int {
        val dz = a.depth - b.depth
        if (dz < -1e-5f) return -1
        if (dz > 1e-5f) return 1
        val dx = a.x - b.x
        if (dx < -1e-5f) return -1
        if (dx > 1e-5f) return 1
        val dy = a.y - b.y
        return when {
            dy < -1e-5f -> -1
            dy > 1e-5f -> 1
            else -> 0
        }
    }

    /** Convenience allocation wrapper for unit tests. */
    fun frame(mode: DotMode, t: Float): List<Dot> {
        val buf = allocateScratch()
        fillFrame(mode, t, buf)
        return buf.toList()
    }
}
