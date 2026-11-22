package dev.pocketagent.agent.vision

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import java.io.ByteArrayOutputStream

/**
 * W1e: the two picture operations [VisionLocator] needs, on the phone's own codec.
 *
 * They are separate from the locator on purpose: Android's bitmap classes cannot run in the module's host unit
 * tests, and the rules worth testing are the locator's. A device gets these; a test injects identities and checks
 * the decision instead.
 *
 * Both are **fail-closed**: bytes that do not decode throw rather than returning something plausible. The locator
 * turns that into `Unavailable`, which is a step that does not happen — the alternative is a confirmation pass that
 * silently looked at a different picture and said yes.
 */
object VisionPng {

    /**
     * Longest side of the confirmation crop.
     *
     * Large enough that a row of small text stays legible after the 4x cap, small enough that the request is one
     * picture's worth of tokens rather than a second screenshot.
     */
    const val MAX_SIDE = 1024

    /** The most a small box is enlarged. Past this, upscaling adds pixels, not information. */
    const val MAX_ZOOM = 4f

    /** Margin around the box, as a fraction of the box itself: room for the frame, and a little context. */
    private const val PAD_FRACTION = 8

    /** Never crop tighter than this inset, whatever the box's size. */
    private const val MIN_PAD = 8

    /**
     * Draws [box] on [png] as a red frame, in the picture's own pixels.
     *
     * Written as four solid bands rather than a Canvas stroke: a frame is an axis-aligned rectangle, and writing its
     * pixels directly is both simpler and deterministic — Canvas rendering is not available in every host that runs
     * this code's tests, and a frame that only appears on a device is a confirmation pass nobody can check.
     */
    fun frame(png: ByteArray, box: VisionLocator.Box): ByteArray {
        val bitmap = decode(png)
        try {
            val width = bitmap.width
            val height = bitmap.height
            // A visible line at any screen size: 1/160th of the short side, between 3 and 12 pixels.
            val stroke = (minOf(width, height) / 160).coerceIn(3, 12)
            val left = box.left.coerceIn(0, width - 1)
            val top = box.top.coerceIn(0, height - 1)
            val right = box.right.coerceIn(left + 1, width)
            val bottom = box.bottom.coerceIn(top + 1, height)
            // A box smaller than the stroke gets the stroke it can hold rather than an inverted rectangle.
            val s = minOf(stroke, right - left, bottom - top)
            band(bitmap, left, top, right - left, s)
            band(bitmap, left, bottom - s, right - left, s)
            band(bitmap, left, top, s, bottom - top)
            band(bitmap, right - s, top, s, bottom - top)
            return compress(bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    /** One solid red rectangle, written straight into the mutable pixels. */
    private fun band(bitmap: Bitmap, x: Int, y: Int, w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        bitmap.setPixels(IntArray(w * h) { Color.RED }, 0, w, x, y, w, h)
    }

    /**
     * Crops [box] out of [png], keeps a margin for the frame, and scales it up for the second look.
     *
     * The margin is what makes the framed crop readable as "look at *this*": the frame sits on the crop's inner
     * edge instead of being cut away by it.
     */
    fun zoom(png: ByteArray, box: VisionLocator.Box): ByteArray {
        val bitmap = decode(png)
        try {
            val padX = maxOf(box.width / PAD_FRACTION, MIN_PAD)
            val padY = maxOf(box.height / PAD_FRACTION, MIN_PAD)
            val left = (box.left - padX).coerceIn(0, bitmap.width - 1)
            val top = (box.top - padY).coerceIn(0, bitmap.height - 1)
            val right = (box.right + padX).coerceIn(left + 1, bitmap.width)
            val bottom = (box.bottom + padY).coerceIn(top + 1, bitmap.height)
            val crop = Bitmap.createBitmap(bitmap, left, top, right - left, bottom - top)
            try {
                val longest = maxOf(crop.width, crop.height)
                // Scale *up* for a small box, and only shrink when the box was nearly the whole screen.
                val target = (MAX_SIDE.toFloat() / longest).coerceIn(1f / MAX_ZOOM, MAX_ZOOM)
                val scaled = if (target < 0.95f || target > 1.05f) {
                    val w = (crop.width * target).toInt().coerceIn(1, MAX_SIDE)
                    val h = (crop.height * target).toInt().coerceIn(1, MAX_SIDE)
                    Bitmap.createScaledBitmap(crop, w, h, true)
                } else {
                    crop
                }
                try {
                    return checkNotNull(underByteCap(scaled)).png
                } finally {
                    if (scaled !== crop) scaled.recycle()
                }
            } finally {
                crop.recycle()
            }
        } finally {
            bitmap.recycle()
        }
    }

    /** M06b: the whole screenshot for the first locate, downscaled to the 1024 long edge and under the byte cap. */
    fun wholeForUpload(png: ByteArray): PreparedVisionImage? = runCatching {
        val bitmap = decode(png)
        try {
            val fit = VisionCropPlan.fit(bitmap.width, bitmap.height, VisionCropPlan.MAX_EDGE)
            val scaled = if (fit.first != bitmap.width || fit.second != bitmap.height) {
                Bitmap.createScaledBitmap(bitmap, fit.first, fit.second, true)
            } else {
                bitmap
            }
            try {
                underByteCap(scaled)
            } finally {
                if (scaled !== bitmap) scaled.recycle()
            }
        } finally {
            bitmap.recycle()
        }
    }.getOrNull()

    /** M06b: the confirmation look uploads only the framed crop, never the whole screen again. */
    fun confirmCrop(png: ByteArray, box: VisionLocator.Box): ByteArray? = runCatching {
        zoom(frame(png, box), box)
    }.getOrNull()

    /**
     * Encodes [bitmap] as PNG under [VisionCropPlan.MAX_BYTES], shrinking the picture when it does not fit.
     *
     * PNG has no quality dial, so the ladder here is dimensions only; `VisionCropPlan.qualities` documents the
     * JPEG order for the day this switches format. A picture that cannot fit after the last step is refused rather
     * than sent oversized.
     */
    private fun underByteCap(bitmap: Bitmap): PreparedVisionImage? {
        var current = bitmap
        var ownsCurrent = false
        try {
            for (step in VisionCropPlan.ladder()) {
                val bytes = compress(current)
                if (bytes.size <= VisionCropPlan.MAX_BYTES) {
                    return PreparedVisionImage(bytes, current.width, current.height)
                }
                val next = Bitmap.createScaledBitmap(
                    current,
                    (current.width * VisionCropPlan.SHRINK).toInt().coerceAtLeast(1),
                    (current.height * VisionCropPlan.SHRINK).toInt().coerceAtLeast(1),
                    true,
                )
                if (ownsCurrent) current.recycle()
                current = next
                ownsCurrent = true
            }
            return null
        } finally {
            if (ownsCurrent) current.recycle()
        }
    }

    /** The first eight bytes every PNG starts with: the capture path promises PNG, and a codec's leniency must not. */
    private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

    /** Decodes mutable ARGB pixels, or refuses: an unreadable picture is not a picture to confirm against. */
    private fun decode(png: ByteArray): Bitmap {
        if (png.size < PNG_SIGNATURE.size || PNG_SIGNATURE.indices.any { png[it] != PNG_SIGNATURE[it] }) {
            throw IllegalArgumentException("not a PNG picture bytes=${png.size}")
        }
        return BitmapFactory.decodeByteArray(
            png,
            0,
            png.size,
            BitmapFactory.Options().apply { inMutable = true },
        ) ?: throw IllegalArgumentException("not a decodable PNG bytes=${png.size}")
    }

    private fun compress(bitmap: Bitmap): ByteArray {
        val out = ByteArrayOutputStream()
        if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
            throw IllegalStateException("the picture could not be encoded")
        }
        return out.toByteArray()
    }
}
