package dev.pocketagent.m0c

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Formats Android `AccessibilityNodeInfo.RangeInfo` into concise, unambiguous state text
 * (within [ControlState]'s 40-char limit) so sliders such as Settings Font Size expose their
 * 1-based step count directly in the accessibility tree instead of forcing the model to guess
 * or confuse 0-based platform indices with 1-based human counting.
 */
internal object RangeStateFormatter {
    const val RANGE_TYPE_INT = 0
    const val RANGE_TYPE_FLOAT = 1
    const val RANGE_TYPE_PERCENT = 2
    const val MAX_OUTPUT_CHARS = 40
    private const val MAX_DISCRETE_STEPS = 20

    fun format(
        rangeType: Int,
        min: Float,
        max: Float,
        current: Float,
        existingStateDescription: String? = null,
    ): String? {
        val existing = existingStateDescription
            ?.replace(Regex("[\\s\\p{Cntrl}]+"), " ")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        if (!min.isFinite() || !max.isFinite() || !current.isFinite() || max <= min) {
            return existing
        }

        val span = (max - min).toDouble()
        val integral = isWhole(min) && isWhole(max) && isWhole(current)
        if (rangeType == RANGE_TYPE_INT || (rangeType == RANGE_TYPE_FLOAT && integral && span in 1.0..19.0)) {
            val minInt = min.roundToInt()
            val maxInt = max.roundToInt()
            if (maxInt > minInt) {
                val curInt = current.roundToInt().coerceIn(minInt, maxInt)
                val total = (maxInt - minInt) + 1
                val oneBased = (curInt - minInt) + 1
                if (total in 2..MAX_DISCRETE_STEPS) {
                    val ratio = "$oneBased/$total"
                    if (existing != null && existing.contains(ratio)) {
                        return existing.take(MAX_OUTPUT_CHARS)
                    }
                    return mergeWithBudget(
                        existing = existing,
                        standalone = "level $ratio (1-based)",
                        suffix = " ($ratio, 1-based)",
                    )
                }
                val pct = percentOf(minInt.toFloat(), maxInt.toFloat(), curInt.toFloat())
                val standalone = if (minInt == 0) "$curInt/$maxInt ($pct%)" else "$pct%"
                if (existing != null && (existing.contains("%") || existing.contains("$curInt/$maxInt"))) {
                    return existing.take(MAX_OUTPUT_CHARS)
                }
                return mergeWithBudget(
                    existing = existing,
                    standalone = standalone,
                    suffix = " ($pct%)",
                )
            }
        }

        val pct = percentOf(min, max, current)
        if (existing != null && existing.contains("%")) {
            return existing.take(MAX_OUTPUT_CHARS)
        }
        return mergeWithBudget(
            existing = existing,
            standalone = "$pct%",
            suffix = " ($pct%)",
        )
    }

    private fun mergeWithBudget(existing: String?, standalone: String, suffix: String): String {
        if (existing == null) return standalone.take(MAX_OUTPUT_CHARS)
        val headBudget = (MAX_OUTPUT_CHARS - suffix.length).coerceAtLeast(0)
        val head = existing.take(headBudget).trimEnd()
        return if (head.isEmpty()) standalone.take(MAX_OUTPUT_CHARS) else "$head$suffix"
    }

    private fun percentOf(min: Float, max: Float, current: Float): Int {
        val ratio = ((current - min).toDouble() / (max - min).toDouble()).coerceIn(0.0, 1.0)
        return (ratio * 100.0).roundToInt().coerceIn(0, 100)
    }

    private fun isWhole(value: Float): Boolean = abs(value - value.roundToInt()) < 1e-4f
}
