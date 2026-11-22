package dev.pocketagent.agent.vision

import kotlin.math.roundToInt

/**
 * M06b: the pure part of the picture-size rules.
 *
 * The Android encode is in [VisionPng]; this object exists so the numbers — the 1024 long edge, the 1.5 MB cap,
 * the shrink order — are testable on a JVM without a Bitmap, which is the part of the oracle that can be proved
 * here. What is *not* proved here is how many bytes a real codec produces for a real screen; that needs the device
 * leg and is said so in the report.
 */
object VisionCropPlan {

    /** Longest side of any uploaded picture (the spec's 1024 px cap). */
    const val MAX_EDGE = 1024

    /** One uploaded picture is at most this many bytes (1.5 MB). */
    const val MAX_BYTES = 1_500_000

    /** Each time the byte cap is missed after the dimension step, the picture shrinks by this factor. */
    const val SHRINK = 0.85

    /**
     * Quality steps for formats that have one. PNG has no quality dial; the shrink ladder is used instead. Kept
     * as data so the order "dimension first, then quality" is visible and a future JPEG path follows it.
     */
    val qualities: List<Int> = listOf(90, 85, 80, 75, 70)

    /** Fits [width]×[height] inside a square of [maxEdge], preserving aspect ratio; never upscales. */
    fun fit(width: Int, height: Int, maxEdge: Int = MAX_EDGE): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return 1 to 1
        val longest = maxOf(width, height)
        if (longest <= maxEdge) return width to height
        val scale = maxEdge.toDouble() / longest
        return (width * scale).roundToInt().coerceAtLeast(1) to
            (height * scale).roundToInt().coerceAtLeast(1)
    }

    /** The number of shrink/encode attempts after the first, for a format without quality. */
    fun ladder(): List<Int> = qualities.indices.toList()
}
