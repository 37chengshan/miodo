package dev.pocketagent.agent.mika

import dev.pocketagent.contracts.Bounds
import kotlin.math.abs

/** Locate the flat editor surface at the app window's bottom; the keyboard lies outside that window. */
internal object WeChatComposerBox {
    fun detect(width: Int, height: Int, app: Bounds, pixel: (Int, Int) -> Int): Bounds? =
        detect(width, height, app, imeTop = null, pixel = pixel)

    fun detect(
        width: Int,
        height: Int,
        app: Bounds,
        imeTop: Int? = null,
        pixel: (Int, Int) -> Int,
    ): Bounds? {
        val left = app.left.coerceIn(0, width)
        val right = app.right.coerceIn(0, width)
        val clampedTop = app.top.coerceIn(0, height)
        val clampedBottom = app.bottom.coerceIn(0, height)
        val effectiveBottom = imeTop?.let { minOf(clampedBottom, it.coerceIn(0, height)) } ?: clampedBottom
        val w = right - left
        if (w < 100 || effectiveBottom <= clampedTop) return null
        // 7 inner horizontal samples keep detection resilient even when typed text or a green Send button sits on the row.
        val xs = listOf(0.20, 0.27, 0.34, 0.41, 0.48, 0.55, 0.62).map { left + (w * it).toInt() }
        val outsideXs = listOf(0.03, 0.05, 0.97).map { left + (w * it).toInt() }
        fun luma(color: Int) = ((color shr 16 and 255) * 3 + (color shr 8 and 255) * 6 + (color and 255)) / 10
        fun neutral(color: Int): Boolean {
            val channels = listOf(color shr 16 and 255, color shr 8 and 255, color and 255)
            return channels.max() - channels.min() <= 16
        }
        fun bgLumaAt(y: Int): Int? {
            val neutralOutside = outsideXs.map { pixel(it, y) }.filter(::neutral).map(::luma).sorted()
            if (neutralOutside.isNotEmpty()) return neutralOutside[neutralOutside.size / 2]
            return null
        }
        fun editorRow(y: Int): Boolean {
            val neutralInner = xs.map { pixel(it, y) }.filter(::neutral)
            if (neutralInner.size < 4) return false
            val values = neutralInner.map(::luma).sorted()
            val median = values[values.size / 2]
            if (values.count { abs(it - median) <= 8 } < 4) return false
            val bgLuma = bgLumaAt(y) ?: return false
            return if (bgLuma < 128) {
                // Dark mode WeChat bottom bar (#191919) vs composer (#222222..#303030) has lower contrast than light mode.
                (median - bgLuma) >= 7
            } else {
                abs(median - bgLuma) >= 9
            }
        }
        fun isBottomBarBgRow(y: Int): Boolean {
            if (y < clampedTop || y >= effectiveBottom) return false
            val bgLuma = bgLumaAt(y) ?: return false
            val neutralInner = xs.map { pixel(it, y) }.filter(::neutral)
            if (neutralInner.size < 4) return false
            val values = neutralInner.map(::luma).sorted()
            val median = values[values.size / 2]
            return abs(median - bgLuma) <= 5
        }
        val step = (w / 240).coerceAtLeast(1)
        val maxSearchAboveBottom = if (imeTop != null) (w * 0.42).toInt() else (w * 0.30).toInt()
        val start = maxOf(clampedTop, effectiveBottom - maxSearchAboveBottom)
        val runs = mutableListOf<Pair<Int, Int>>()
        var first = -1
        var last = -1
        for (y in start until effectiveBottom step step) {
            if (editorRow(y)) {
                if (first < 0) first = y
                last = y + step
            } else if (first >= 0 && y - last > w / 40) {
                runs += first to last
                first = -1
            }
        }
        if (first >= 0) runs += first to last
        val box = runs.lastOrNull { (top, end) ->
            val heightOk = end - top in (w * 0.042).toInt()..(w * 0.42).toInt()
            val bottomGap = effectiveBottom - end
            val maxBottomGap = if (imeTop != null) (w * 0.12).toInt() else (w * 0.10).toInt()
            val bottomOk = bottomGap in step..maxBottomGap
            val topTransitionOk = top - step < clampedTop || !editorRow(top - step)
            val bottomTransitionOk = end < effectiveBottom && !editorRow(minOf(effectiveBottom - 1, end + step))
            val bottomBarFollowsOk = (end until minOf(effectiveBottom, end + maxOf(step * 2, (w * 0.015).toInt())) step step)
                .any(::isBottomBarBgRow)
            heightOk && bottomOk && topTransitionOk && bottomTransitionOk && bottomBarFollowsOk
        } ?: return null
        return Bounds(left + (w * 0.15).toInt(), box.first, left + (w * 0.80).toInt(), box.second)
    }
}
