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
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.pocketagent.appui.glass.rememberReducedMotion
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * "Working" as Grok shows it (tt 11-29: the square dot matrix read as a radar): a small round cluster of tiny dots
 * laid out like a sunflower head, each one twinkling on its own beat while the cluster turns slowly. One ink colour,
 * the dots' brightness does the work. Pure draw phase (the clock is read inside the Canvas), so it never recomposes;
 * with reduced motion it holds still at a fixed mix of light and dim dots.
 */
@Composable
internal fun ThinkingDots(color: Color, modifier: Modifier = Modifier, size: Dp = 18.dp) {
    val reduced = rememberReducedMotion()
    val clock = if (reduced) null else rememberInfiniteTransition(label = "dots").animateFloat(0f, 1f,
        infiniteRepeatable(tween(DotCluster.LOOP_MS, easing = LinearEasing), RepeatMode.Restart), label = "t") // ambient: a clock, not a response
    Canvas(modifier.size(size)) {
        val half = this.size.minDimension / 2f
        val dot = half * 0.125f // small, with air between them: separate dots, not a blob
        val reach = half - dot
        val t = clock?.value
        rotate(if (t == null) 0f else t * 360f) {
            for (i in 0 until DotCluster.N) {
                val (x, y) = DotCluster.position(i)
                val lit = if (t == null) DotCluster.still(i) else DotCluster.light(i, t)
                // Outer dots a little smaller, as in the reference: the cluster reads round, not as a grid.
                val r = dot * (1f - 0.35f * DotCluster.radius(i))
                drawCircle(color.copy(alpha = (0.42f + 0.58f * lit) * color.alpha), radius = r, center = Offset(center.x + x * reach, center.y + y * reach))
            }
        }
    }
}

/** The cluster, kept out of Compose so a test can check it. Positions are in -1..1; [light] is 0..1 at loop time t in 0..1. */
internal object DotCluster {
    const val N = 21
    /** One slow turn per loop; every dot's twinkle runs a whole number of times per loop, so the loop has no seam. */
    const val LOOP_MS = 6000
    private const val GOLDEN = 2.3999632f

    fun radius(i: Int): Float = sqrt((i + 0.5f) / N)
    fun position(i: Int): Pair<Float, Float> { val r = radius(i); val a = i * GOLDEN; return r * cos(a) to r * sin(a) }

    fun light(i: Int, t: Float): Float {
        // Phases spread by the golden ratio and beats cycling 4..7, so at any moment a few dots are bright, never all or none.
        val phase = (i * 0.618034f) % 1f
        val beats = 4 + (i * 3) % 4
        val s = 0.5f + 0.5f * sin(2 * PI * (t * beats + phase)).toFloat()
        return s * s * s * s // mostly dim, a few bright at a time
    }

    /** Reduced motion: a fixed scatter of bright dots. */
    fun still(i: Int): Float = if ((i * 0.618034f) % 1f > 0.6f) 0.9f else 0.25f
}
