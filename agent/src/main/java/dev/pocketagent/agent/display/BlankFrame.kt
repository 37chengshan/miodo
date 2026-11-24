package dev.pocketagent.agent.display

/*
 * Ported from PhoneGo, commit 5283a24 (MIT), phoneagent/devices/virtual.py and the helper's frame statistics.
 *
 *   Source:   https://github.com/HKUDS/PhoneGo
 *   Files:    phoneagent/devices/virtual.py (frame_state), android-helper/.../Main.java (frame statistics)
 *   Licence:  MIT, Copyright (c) 2024 xuyifan-0731, Copyright (c) 2025 yangqin-jiang
 *
 * What changed: PhoneGo computes the numbers in its helper and prints them on the FRAME line. Our helper's line does
 * not survive the long-lived shell (measured 2026-11-19 — only the PNG file arrives), so the sampling happens here,
 * on the PNG the capture path already wrote. The judgement is the same: under 1% of sampled pixels are not black,
 * so the display is not drawing.
 */

/**
 * Is this frame a display that is drawing nothing?
 *
 * The moment after a task is moved between displays is a black one: the platform has taken the app away and has not
 * drawn anything on the display it left. A screen like that is *not* a page the run failed to change and not a
 * screen the model may plan against — it is a transient, and the loop waits briefly and captures again.
 *
 * The numbers are PhoneGo's (MIT): a pixel counts as black when `r + g + b <= 24`, and the display is blank when
 * fewer than 1% of sampled pixels are not black.
 */
object BlankFrame {

    /** PhoneGo's dark threshold: `r + g + b > 24` is a pixel that has something in it. */
    const val DARK_SUM = 24

    /** PhoneGo: under 1% non-black is a blank display. Per-mille, so the threshold is not lost to truncation. */
    const val BLANK_PERMILLE = 10

    /**
     * A coarse grid, the same one the FLAG_SECURE check uses: 40 x 60 = 2400 points over a phone-sized frame.
     *
     * Coarse on purpose: a few thousand `getPixel` calls cost nothing next to the capture, and the ratio does not
     * need a full scan — a status bar or a single spinner on a black frame is nowhere near 1%.
     */
    const val SAMPLE_COLUMNS = 40
    const val SAMPLE_ROWS = 60

    /** True when a frame with [nonBlackPermille] non-black pixels is a blank display. */
    fun isBlank(nonBlackPermille: Int): Boolean = nonBlackPermille in 0 until BLANK_PERMILLE
}

/**
 * What one frame says about itself: whether it is one flat colour, and how much of it is not black.
 *
 * Both facts come from one decoded frame and one sampling pass: decoding is the expensive half, and two passes
 * over the same bitmap is the second decode this class exists to avoid.
 */
data class FrameFacts(
    val singleColour: Boolean,
    val nonBlackPermille: Int,
    /**
     * The picture's own pixel size, measured on the same decode.
     *
     * A window screenshot is cropped and can be scaled, so this is not the display's size; a caller turning a point
     * inside the picture into a screen point needs it (VD-1124 H2). Zero means "not measured".
     */
    val width: Int = 0,
    val height: Int = 0,
) {

    /** A display that is drawing nothing (PhoneGo's <1% rule). */
    val blank: Boolean get() = BlankFrame.isBlank(nonBlackPermille)

    companion object {
        /** A frame that could not be measured is neither flat nor blank: guessing either way would refuse a page. */
        val UNKNOWN = FrameFacts(singleColour = false, nonBlackPermille = 100)

        /**
         * Samples [width] x [height] pixels through [pixel] and answers both questions.
         *
         * [singleColour] is the FLAG_SECURE signature: almost nothing varies over the frame. The rule is the one
         * the device already proved (2026-11-19, 5560): a drawn settings page sampled on this grid hit its white
         * background and its faint divider shade, so "every pixel identical" was wrong; "at most two distinct
         * shades" is what a flat capture produces and a page does not.
         *
         * Non-black is counted independently: `r + g + b > 24`, PhoneGo's threshold (MIT).
         */
        fun sample(width: Int, height: Int, pixel: (x: Int, y: Int) -> Int): FrameFacts {
            if (width <= 0 || height <= 0) return FrameFacts(singleColour = true, nonBlackPermille = 0)
            val seen = HashSet<Int>()
            var nonBlack = 0
            var total = 0
            for (xi in 0 until BlankFrame.SAMPLE_COLUMNS) {
                val x = xi * (width - 1) / (BlankFrame.SAMPLE_COLUMNS - 1)
                for (yi in 0 until BlankFrame.SAMPLE_ROWS) {
                    val y = yi * (height - 1) / (BlankFrame.SAMPLE_ROWS - 1)
                    val colour = pixel(x, y)
                    seen += colour and 0xF8F8F8
                    val r = (colour shr 16) and 0xFF
                    val g = (colour shr 8) and 0xFF
                    val b = colour and 0xFF
                    if (r + g + b > BlankFrame.DARK_SUM) nonBlack++
                    total++
                }
            }
            return FrameFacts(
                singleColour = seen.size <= 2,
                nonBlackPermille = if (total == 0) 0 else nonBlack * 1000 / total,
                width = width,
                height = height,
            )
        }
    }
}
