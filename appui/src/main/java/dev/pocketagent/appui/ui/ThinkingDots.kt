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
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

/**
 * "Thinking" as a small dot matrix in the brand colour (tt 11-28, reference video wskq4pMB5fbKQ-E2): a faint 7x7 grid
 * where light ripples out from the centre, then breaks into scattered sparks, in a 4 s loop. Pure draw phase (the
 * clock is read inside the Canvas), so it never recomposes; with reduced motion only the centre is lit.
 */
@Composable
internal fun ThinkingDots(color: Color, modifier: Modifier = Modifier, size: Dp = 18.dp) {
    val reduced = rememberReducedMotion()
    val clock = if (reduced) null else rememberInfiniteTransition(label = "dots").animateFloat(0f, 1f,
        infiniteRepeatable(tween(DotField.LOOP_MS, easing = LinearEasing), RepeatMode.Restart), label = "t") // ambient: a clock, not a response
    Canvas(modifier.size(size)) {
        val n = DotField.N
        val pitch = this.size.minDimension / n
        val r = pitch * 0.36f
        val t = clock?.value ?: -1f
        for (y in 0 until n) for (x in 0 until n) {
            val lit = if (t < 0f) (if (x == n / 2 && y == n / 2) 1f else 0f) else DotField.light(x, y, t)
            val c = Offset((x + 0.5f) * pitch, (y + 0.5f) * pitch)
            // A lit dot gets a soft halo, as the reference's glowing pixels.
            if (lit > 0.35f) drawCircle(color.copy(alpha = 0.22f * lit), radius = r * 1.9f, center = c)
            drawCircle(color.copy(alpha = 0.16f + 0.84f * lit), radius = r * (0.85f + 0.35f * lit), center = c)
        }
    }
}

/** The brightness field, kept out of Compose so a test can check it: [light] is 0..1 for dot (x, y) at loop time t in 0..1. */
internal object DotField {
    const val N = 7
    const val LOOP_MS = 4000
    private const val C = (N - 1) / 2f
    private const val RIPPLE_END = 0.42f

    fun light(x: Int, y: Int, t: Float): Float {
        val d = hypot(x - C, y - C)
        // Ripple: a ring from the centre to the corners, twice, the second fainter.
        val ripple = if (t < RIPPLE_END) {
            val p = t / RIPPLE_END
            val ring = { front: Float -> exp(-((d - front) * (d - front)) / 0.45f) }
            max(ring(p * 2f * 4.6f - 0.3f), 0.6f * ring((p * 2f - 1f) * 4.6f - 0.3f))
        } else 0f
        // Sparks: each dot has its own phase and rate; only the top of a sharp sine lights it, so a few at a time.
        val h = hash(x, y)
        val s = sin(2 * PI * (t * (2f + 2f * h) + h)).toFloat()
        val spark = max(0f, s).let { it * it * it * it * it * it }
        val sparkWeight = smooth((t - RIPPLE_END + 0.06f) / 0.12f) * smooth((1f - t) / 0.08f)
        return max(ripple, spark * sparkWeight).coerceIn(0f, 1f)
    }

    private fun smooth(v: Float): Float { val c = v.coerceIn(0f, 1f); return c * c * (3 - 2 * c) }

    private fun hash(x: Int, y: Int): Float {
        var h = x * 374761393 + y * 668265263
        h = (h xor (h ushr 13)) * 1274126177
        return ((h xor (h ushr 16)) and 0xFFFF) / 65535f
    }
}
