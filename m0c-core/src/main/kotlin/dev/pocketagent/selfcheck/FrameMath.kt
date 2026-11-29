/*
 * Ported from Mika — https://github.com/wangzan101/Mika, commit 6408516c6639e474fbd9953be4c4bf7f0e21b763
 * Original: `cap/phone/display/FrameMath.kt`, Apache-2.0. See NOTICE at the repository root.
 *
 * Changes from upstream: added [containsColor], because the vivo failure this check exists for is not only "black
 * frame" — the helper once returned a mirror of the owner's screen, and a picture of the wrong page has plenty of
 * contrast. The self-check page paints one known colour; a frame without it is the wrong screen, whatever its pixels
 * otherwise look like.
 *
 * No Android types: the caller supplies a pixel reader, so the grid and the rules run in a JVM test.
 */
package dev.pocketagent.selfcheck

import kotlin.math.abs

object FrameMath {
    const val GRID_W = 12
    const val GRID_H = 24
    private const val CELL_SAMPLES = 4
    private const val CELL_DELTA = 16
    private const val MIN_CELLS = 3
    private const val BLACK_SAMPLES = 24
    private const val BLACK_LEVEL = 8
    private const val BLANK_SPREAD = 8

    /** A 12×24 grid, each cell the mean luma of a 4×4 sample. */
    fun lumaGrid(width: Int, height: Int, pixel: (Int, Int) -> Int): IntArray {
        val out = IntArray(GRID_W * GRID_H)
        val cw = width / GRID_W
        val ch = height / GRID_H
        if (cw == 0 || ch == 0) return out
        for (gy in 0 until GRID_H) for (gx in 0 until GRID_W) {
            var sum = 0L
            for (sy in 0 until CELL_SAMPLES) for (sx in 0 until CELL_SAMPLES) {
                sum += luma(pixel(gx * cw + sx * cw / CELL_SAMPLES, gy * ch + sy * ch / CELL_SAMPLES))
            }
            out[gy * GRID_W + gx] = (sum / (CELL_SAMPLES * CELL_SAMPLES)).toInt()
        }
        return out
    }

    /** Enough cells changed materially: a page change or a moving strip, not a cursor blink. */
    fun differs(a: IntArray?, b: IntArray?): Boolean {
        if (a == null || b == null || a.size != b.size) return false
        return a.indices.count { abs(a[it] - b[it]) > CELL_DELTA } >= MIN_CELLS
    }

    /** At least 99.5% of sampled points are each channel ≤ [BLACK_LEVEL]: a black frame, not a dark theme. */
    fun isBlack(width: Int, height: Int, pixel: (Int, Int) -> Int): Boolean {
        if (width <= 1 || height <= 1) return false
        var dark = 0
        val total = BLACK_SAMPLES * BLACK_SAMPLES
        for (gy in 0 until BLACK_SAMPLES) for (gx in 0 until BLACK_SAMPLES) {
            val p = pixel(gx * (width - 1) / (BLACK_SAMPLES - 1), gy * (height - 1) / (BLACK_SAMPLES - 1))
            if ((p shr 16 and 0xff) <= BLACK_LEVEL && (p shr 8 and 0xff) <= BLACK_LEVEL && (p and 0xff) <= BLACK_LEVEL) {
                dark++
            }
        }
        return dark * 1000 >= total * 995
    }

    /** A picture with practically no contrast: a uniformly white page, or a blank surface. */
    fun isBlank(width: Int, height: Int, pixel: (Int, Int) -> Int): Boolean {
        if (width <= 1 || height <= 1) return true
        val grid = lumaGrid(width, height, pixel)
        if (grid.isEmpty()) return true
        return grid.max() - grid.min() < BLANK_SPREAD
    }

    /**
     * Whether [argb] appears in the frame within [tolerance] per channel.
     *
     * Sampled on a 64×128 lattice (plus the exact requested colour check), which is more than enough for the
     * self-check page's marker block and cheap enough for a 1080×2400 frame.
     */
    fun containsColor(width: Int, height: Int, argb: Int, tolerance: Int = 12, pixel: (Int, Int) -> Int): Boolean {
        if (width <= 0 || height <= 0) return false
        val r0 = argb shr 16 and 0xff
        val g0 = argb shr 8 and 0xff
        val b0 = argb and 0xff
        for (gy in 0 until 128) for (gx in 0 until 64) {
            val p = pixel(gx * (width - 1) / 63, gy * (height - 1) / 127)
            if (near(p, r0, g0, b0, tolerance)) return true
        }
        // A very small marker could sit between two samples; the exact pixel scan is bounded and only runs when the
        // lattice missed, which on the self-check page is the failure path rather than the common one.
        var y = 0
        while (y < height) {
            var x = 0
            while (x < width) {
                if (near(pixel(x, y), r0, g0, b0, tolerance)) return true
                x++
            }
            y++
        }
        return false
    }

    private fun near(p: Int, r: Int, g: Int, b: Int, tolerance: Int): Boolean =
        abs((p shr 16 and 0xff) - r) <= tolerance &&
            abs((p shr 8 and 0xff) - g) <= tolerance &&
            abs((p and 0xff) - b) <= tolerance

    private fun luma(p: Int) = ((p shr 16 and 0xff) * 3 + (p shr 8 and 0xff) * 6 + (p and 0xff)) / 10
}
