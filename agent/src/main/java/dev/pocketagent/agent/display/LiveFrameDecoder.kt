package dev.pocketagent.agent.display

import android.graphics.Bitmap
import android.graphics.BitmapFactory

/**
 * M01c: turns a helper PNG into the small still the live window shows.
 *
 * The screenshot is the display's own pixels (up to 1080×2400). The window never needs that: 720 on the longest
 * side keeps a tap ring and a line of text readable while keeping one retained frame around 2 MB instead of 10.
 *
 * ARGB_8888 on purpose: exactly one frame is retained at a time, the image is composited over a dark/glass window,
 * and RGB_565's banding on gradients and antialiased text is visible at this size. The memory cost is bounded by the
 * 720 cap, not by the source.
 *
 * The decoder never keeps a reference beyond the returned bitmap, and it recycles only the intermediate bitmap it
 * decoded and then scaled — that one was never handed out. A frame that has been published is never recycled by this
 * app (the UI may still be drawing it); the GC owns it once the flow has moved on.
 */
object LiveFrameDecoder {

    /** Longest side of a published still, in pixels. */
    const val MAX_SIDE = 720

    /**
     * Decodes [png] at most [maxSide] on its longest side, or null when it is not a picture this codec can read.
     *
     * Same two-pass shape as the mascot cache: bounds first (nothing is allocated), a power-of-two `inSampleSize`
     * near the target, then an exact scale. Never upscales.
     */
    fun decode(png: ByteArray, maxSide: Int = MAX_SIDE): Bitmap? {
        if (png.isEmpty() || maxSide <= 0) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(png, 0, png.size, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) return null

        val longest = maxOf(width, height)
        var sample = 1
        while (longest / (sample * 2) >= maxSide) sample *= 2

        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeByteArray(png, 0, png.size, options) ?: return null
        val decodedLongest = maxOf(decoded.width, decoded.height)
        if (decodedLongest <= maxSide) return decoded

        val scale = maxSide.toFloat() / decodedLongest
        val w = (decoded.width * scale).toInt().coerceAtLeast(1)
        val h = (decoded.height * scale).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(decoded, w, h, true)
        if (scaled !== decoded) decoded.recycle()
        return scaled
    }

    /**
     * U18: detects blank or solid-colour virtual-display screens (e.g. Android's empty
     * `SecondaryDisplayLauncher` `#EAEBF2` background before the target app renders, or an
     * unpainted black surface).
     *
     * Samples a 10×16 grid inside the central 90%×84% body (skipping status/nav bar fringes)
     * and checks whether at least 98% of sampled pixels sit within ±14 RGB of the dominant
     * colour. Tiny synthetic test bitmaps (<24 px on either edge) are never treated as blank.
     */
    fun isBlankScreen(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 24 || h < 24) return false

        val cols = 10
        val rows = 16
        val xStart = (w * 0.05f).toInt().coerceAtLeast(0)
        val xEnd = (w * 0.95f).toInt().coerceAtMost(w - 1)
        val yStart = (h * 0.08f).toInt().coerceAtLeast(0)
        val yEnd = (h * 0.92f).toInt().coerceAtMost(h - 1)
        if (xEnd <= xStart || yEnd <= yStart) return false

        val samples = IntArray(cols * rows)
        val bucketCounts = HashMap<Int, Int>(16)
        var dominantBucket = 0
        var dominantCount = 0
        var dominantPixel = 0
        var idx = 0

        for (r in 0 until rows) {
            val y = yStart + (yEnd - yStart) * r / (rows - 1)
            for (c in 0 until cols) {
                val x = xStart + (xEnd - xStart) * c / (cols - 1)
                val px = bitmap.getPixel(x, y)
                samples[idx++] = px
                val bucket = (((px ushr 16) and 0xF0) shl 4) or
                    ((px ushr 8) and 0xF0) or
                    ((px and 0xF0) ushr 4)
                val next = (bucketCounts[bucket] ?: 0) + 1
                bucketCounts[bucket] = next
                if (next > dominantCount) {
                    dominantCount = next
                    dominantBucket = bucket
                    dominantPixel = px
                }
            }
        }
        if (idx == 0) return false

        val refR = (dominantPixel ushr 16) and 0xFF
        val refG = (dominantPixel ushr 8) and 0xFF
        val refB = dominantPixel and 0xFF
        var varied = 0
        for (i in 0 until idx) {
            val px = samples[i]
            val dr = kotlin.math.abs(((px ushr 16) and 0xFF) - refR)
            val dg = kotlin.math.abs(((px ushr 8) and 0xFF) - refG)
            val db = kotlin.math.abs((px and 0xFF) - refB)
            if (dr > 14 || dg > 14 || db > 14) {
                varied++
            }
        }
        // Less than 2% non-background pixels across the main screen area means no app content has rendered yet.
        return varied * 100 < idx * 2 && dominantBucket >= 0
    }
}
