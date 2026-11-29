package dev.pocketagent.agent.mika

import dev.pocketagent.contracts.Bounds
import kotlin.math.abs

/** Locate the flat editor surface at the app window's bottom; the keyboard lies outside that window. */
internal object WeChatComposerBox {
    fun detect(width: Int, height: Int, app: Bounds, pixel: (Int, Int) -> Int): Bounds? {
        val left = app.left.coerceIn(0, width)
        val right = app.right.coerceIn(0, width)
        val bottom = app.bottom.coerceIn(0, height)
        val w = right - left
        if (w < 100 || bottom <= app.top) return null
        val xs = listOf(0.23, 0.46, 0.68).map { left + (w * it).toInt() }
        val outside = left + (w * 0.10).toInt()
        fun luma(color: Int) = ((color shr 16 and 255) * 3 + (color shr 8 and 255) * 6 + (color and 255)) / 10
        fun neutral(color: Int): Boolean {
            val channels = listOf(color shr 16 and 255, color shr 8 and 255, color and 255)
            return channels.max() - channels.min() <= 12
        }
        fun editorRow(y: Int): Boolean {
            if (xs.count { neutral(pixel(it, y)) } < 2) return false
            val values = xs.map { luma(pixel(it, y)) }.sorted()
            val median = values[1]
            return values.count { abs(it - median) <= 8 } >= 2 && abs(median - luma(pixel(outside, y))) >= 9
        }
        val step = (w / 240).coerceAtLeast(1)
        val start = maxOf(app.top, bottom - (w * 0.30).toInt(), 0)
        val runs = mutableListOf<Pair<Int, Int>>()
        var first = -1
        var last = -1
        for (y in start until bottom step step) {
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
            end - top in (w * 0.045).toInt()..(w * 0.40).toInt() && bottom - end <= w * 0.16
        } ?: return null
        return Bounds(left + (w * 0.15).toInt(), box.first, left + (w * 0.80).toInt(), box.second)
    }
}
