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
import dev.pocketagent.appui.glass.LocalCovered
import dev.pocketagent.appui.glass.rememberReducedMotion

/**
 * The thinking mark, replayed from Grok itself (tt 12-02: 1:1, nothing invented).
 *
 * Measured frame by frame from Grok's screen recording: a flat lattice of ~14 dots (an outer ring of small light dots,
 * an inner ring, a centre) turning slowly, while a few dots at a time swell and go black and fade back. Grok shows two
 * paces of it: a dark busy one while it reasons or summarises, and a pale quiet one while a search runs. Both are
 * played back from the measured data in [GrokDotsData], not drawn from a formula.
 */
enum class DotMode {
    /** Reasoning or summarising: the dark, busy loop. */
    Thinking,
    /** A tool or search is running: the pale, quiet loop. */
    Searching,
    /** Finished: one still frame. */
    Done,
}

/** A step label maps to Grok's two paces: summarising is still thinking; anything a tool does is searching. */
internal fun dotModeForStep(label: String?): DotMode {
    val s = label?.trim()?.lowercase().orEmpty()
    if (s.isEmpty()) return DotMode.Thinking
    val thinking = s.contains("思考") || s.contains("总结") || s.contains("汇总") || s.contains("整理") || s.contains("撰写") ||
        s.contains("归纳") || s.contains("think") || s.contains("summariz") || s.contains("draft") || s.contains("writing")
    return if (thinking) DotMode.Thinking else DotMode.Searching
}

@Composable
internal fun ThinkingDots(
    color: Color,
    modifier: Modifier = Modifier,
    size: Dp = 18.dp,
    mode: DotMode = DotMode.Thinking,
) {
    val reduced = rememberReducedMotion()
    val still = LocalCovered.current || mode == DotMode.Done || reduced
    val loop = GrokDots.loopFor(mode)
    // Ambient clock (rememberInfiniteTransition does not hold ComposeTestRule idle); read only while drawing.
    val clock = if (still) null else rememberInfiniteTransition(label = "grokDots").animateFloat(
        0f, 1f, infiniteRepeatable(tween(loop.durationMs, easing = LinearEasing), RepeatMode.Restart), label = "t",
    )
    Canvas(modifier.size(size)) {
        val half = this.size.minDimension / 2f
        GrokDots.draw(loop, clock?.value ?: 0f) { x, y, r, a ->
            drawCircle(color.copy(alpha = (a * color.alpha).coerceIn(0f, 1f)), r * half, Offset(center.x + x * half, center.y + y * half))
        }
    }
}

/** The measured loops, decoded once; [draw] interpolates between the 30 fps frames so it plays smoothly at 60. */
internal object GrokDots {
    class Loop(val frames: Int, val start: IntArray, val x: FloatArray, val y: FloatArray, val r: FloatArray, val a: FloatArray,
               val next: IntArray, val incoming: BooleanArray) {
        val durationMs: Int get() = frames * 1000 / GrokDotsData.FPS
        fun count(f: Int) = start[f + 1] - start[f]
    }

    val thinking: Loop
    val searching: Loop

    init {
        val b = java.util.Base64.getDecoder().decode(GrokDotsData.B64)
        var p = 0
        fun read(frames: Int): Loop {
            val start = IntArray(frames + 1)
            val xs = ArrayList<Float>(); val ys = ArrayList<Float>(); val rs = ArrayList<Float>(); val al = ArrayList<Float>(); val nx = ArrayList<Int>()
            for (f in 0 until frames) {
                start[f] = xs.size
                repeat(b[p++].toInt() and 0xFF) {
                    xs += b[p++] / 127f; ys += b[p++] / 127f
                    rs += (b[p++].toInt() and 0xFF) / 255f; al += (b[p++].toInt() and 0xFF) / 255f
                    nx += b[p++].toInt() and 0xFF
                }
            }
            start[frames] = xs.size
            val incoming = BooleanArray(xs.size)
            for (f in 0 until frames) {
                val g = (f + 1) % frames
                for (i in start[f] until start[f + 1]) if (nx[i] != 255) incoming[start[g] + nx[i]] = true
            }
            return Loop(frames, start, xs.toFloatArray(), ys.toFloatArray(), rs.toFloatArray(), al.toFloatArray(), nx.toIntArray(), incoming)
        }
        thinking = read(GrokDotsData.THINKING_FRAMES)
        searching = read(GrokDotsData.SEARCHING_FRAMES)
    }

    fun loopFor(mode: DotMode) = if (mode == DotMode.Searching) searching else thinking

    /**
     * One moment [t] (0..1 of the loop): each dot moves, grows and darkens towards the same dot in the next frame;
     * a dot with no successor fades out, one with no predecessor fades in. Coordinates are in icon radii (unit circle).
     */
    inline fun draw(loop: Loop, t: Float, dot: (x: Float, y: Float, r: Float, a: Float) -> Unit) {
        val pos = (t.coerceIn(0f, 1f) * loop.frames).let { if (it >= loop.frames) 0f else it }
        val f = pos.toInt()
        val u = pos - f
        val g = (f + 1) % loop.frames
        for (i in loop.start[f] until loop.start[f + 1]) {
            val n = loop.next[i]
            if (n == 255) { dot(loop.x[i], loop.y[i], loop.r[i], loop.a[i] * (1f - u)); continue }
            val j = loop.start[g] + n
            dot(loop.x[i] + (loop.x[j] - loop.x[i]) * u, loop.y[i] + (loop.y[j] - loop.y[i]) * u,
                loop.r[i] + (loop.r[j] - loop.r[i]) * u, loop.a[i] + (loop.a[j] - loop.a[i]) * u)
        }
        for (j in loop.start[g] until loop.start[g + 1]) if (!loop.incoming[j]) dot(loop.x[j], loop.y[j], loop.r[j], loop.a[j] * u)
    }
}
