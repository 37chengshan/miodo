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
}
