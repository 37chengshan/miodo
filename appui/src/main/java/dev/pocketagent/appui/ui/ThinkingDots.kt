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
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.pocketagent.appui.glass.rememberReducedMotion
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** What the sphere is doing; each state moves differently (Grok reference, tt 11-29: "grok 是一个球体，然后有几种状态"). */
enum class DotMode {
    /** The model is thinking: the sphere turns briskly and many dots flare dark. */
    Thinking,
    /** A step is under way (opening an app, searching): the sphere turns, a few dots flare. */
    Working,
    /** Waiting for the owner: the sphere stops turning and breathes slowly. */
    Waiting,
    /** Finished: the sphere at rest, no motion. */
    Done,
}

/**
 * "Working" as Grok shows it: a small sphere of dots turning in 3D. Dots facing you are bigger and darker, the ones on
 * the rim small and faint, and a few at a time flare black and swell. One ink colour; depth and brightness do the
 * work. Pure draw phase (the clock is read inside the Canvas), so it never recomposes; reduced motion, [DotMode.Done]
 * and [DotMode.Waiting] at rest draw the still sphere.
 */
@Composable
internal fun ThinkingDots(color: Color, modifier: Modifier = Modifier, size: Dp = 18.dp, mode: DotMode = DotMode.Thinking) {
    val reduced = rememberReducedMotion()
    val clock = if (reduced || mode == DotMode.Done) null else rememberInfiniteTransition(label = "sphere").animateFloat(0f, 1f,
        infiniteRepeatable(tween(DotSphere.LOOP_MS, easing = LinearEasing), RepeatMode.Restart), label = "t") // ambient: a clock, not a response
    Canvas(modifier.size(size)) {
        val half = this.size.minDimension / 2f
        val dot = half * 0.12f // small dots with air between them, as in the reference
        val reach = half - dot
        val t = clock?.value
        val m = if (t == null) DotMode.Done else mode
        DotSphere.frame(m, t ?: 0f).forEach { d ->
            drawCircle(
                color.copy(alpha = d.alpha * color.alpha),
                radius = dot * d.scale,
                center = Offset(center.x + d.x * reach, center.y + d.y * reach),
            )
        }
    }
}

/** The sphere, kept out of Compose so a test can check it. */
internal object DotSphere {
    const val N = 22
    /** Every turn and every flare repeats a whole number of times per loop, so the loop has no seam. */
    const val LOOP_MS = 12_000
    private const val GOLDEN = 2.3999632f
    private const val TILT = 0.38f // the axis leans toward you, so the top of the ball shows

    class Dot(val x: Float, val y: Float, val depth: Float, val alpha: Float, val scale: Float)

    /** A Fibonacci sphere: N points spread evenly over the surface. */
    private val points: List<Triple<Float, Float, Float>> = (0 until N).map { i ->
        val y = 1f - 2f * (i + 0.5f) / N
        val r = sqrt(1f - y * y)
        val a = i * GOLDEN
        Triple(r * cos(a), y, r * sin(a))
    }

    private fun turns(mode: DotMode) = when (mode) { DotMode.Thinking -> 3; DotMode.Working -> 2; else -> 0 }

    /** 0..1: how hard dot [i] flares at loop time [t]. */
    fun flare(mode: DotMode, i: Int, t: Float): Float {
        if (mode == DotMode.Done || mode == DotMode.Waiting) return 0f
        val phase = (i * 0.618034f) % 1f
        val beats = (if (mode == DotMode.Thinking) 9 else 6) + (i * 3) % 4
        val s = 0.5f + 0.5f * sin(2 * PI * (t * beats + phase)).toFloat()
        // Thinking: a softer power, so more dots flare at once; working: a sharp one, a few sparks.
        return if (mode == DotMode.Thinking) s * s * s * s else s * s * s * s * s * s * s * s
    }

    /** The dots at loop time [t] in 0..1, back to front, positions in -1..1. */
    fun frame(mode: DotMode, t: Float): List<Dot> {
        val spin = 2 * PI.toFloat() * turns(mode) * t
        val cs = cos(spin); val sn = sin(spin)
        val ct = cos(TILT); val st = sin(TILT)
        val breathe = if (mode == DotMode.Waiting) 0.72f + 0.28f * sin(2 * PI * 6 * t).toFloat() else 1f
        return points.mapIndexed { i, (x0, y0, z0) ->
            // Turn about the vertical axis, then lean the axis toward the viewer.
            val x1 = x0 * cs + z0 * sn
            val z1 = -x0 * sn + z0 * cs
            val y2 = y0 * ct - z1 * st
            val z2 = y0 * st + z1 * ct
            val near = (z2 + 1f) / 2f // 0 at the back, 1 facing you
            val f = flare(mode, i, t) * near // a flare on the far side stays hidden behind the ball
            Dot(
                x = x1, y = y2, depth = z2,
                alpha = ((0.14f + 0.42f * near) * (1f - f) + f) * breathe,
                scale = (0.45f + 0.55f * near) * (1f + 0.4f * f),
            )
        }.sortedBy { it.depth }
    }
}
