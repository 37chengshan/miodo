/*
 * Ported from Mika — https://github.com/wangzan101/Mika, commit 6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Original: app/src/main/java/com/wangzan101/mika/cap/phone/a11y/ClickFallback.kt (mayBeOutward, pickTarget)
 *   Apache-2.0, Copyright Mika authors. See NOTICE at the repository root.
 *
 * Changes from upstream: package moved; the outward-action test is delegated to this repo's own [RiskWords]
 * instead of Mika's IrreversibleDetector, because that table is already the one the approval gate uses — two
 * different word lists deciding "is this sensitive" would be a bug waiting for the first disagreement. The
 * target-picking rule (smallest candidate under a share of the screen) is upstream's.
 */
package dev.pocketagent.engine

/**
 * When a tap that did nothing may be retried on a second channel.
 *
 * Two ways to press a control, and they are not equivalent: a semantic click (`ACTION_CLICK`) goes through the
 * node's own handler, while a coordinate tap goes to whatever pixel is there. Some custom-drawn controls only
 * answer one of them, so a tap that had no effect on one channel is worth one try on the other.
 *
 * **But not for a sensitive action.** A send, a payment or a delete that reports nothing may still have been
 * delivered — a double delivery of any of those is worse than a failed tap. So this policy only ever allows the
 * second channel for a control whose own words say it is ordinary, and the sensitive check is [RiskLabels] — the
 * same table the approval gate reads, so the two can never disagree about what "sensitive" means.
 */
object ClickFallback {

    /**
     * A control that may be pressed on a second channel.
     *
     * [label] is what the owner sees; [resourceId] is checked too because a self-drawn icon often has no label but
     * a telling id (`btn_send`).
     */
    fun mayFallback(label: String?, resourceId: String?): Boolean {
        val text = label?.trim().orEmpty()
        // No words, no second channel: an unlabeled icon is exactly where a send arrow hides, and an obfuscated id
        // ("a7x") says nothing either way. Ordinary is something a control has to show, not something it is
        // assumed to be (PORT-BACKLOG invariant: sensitive taps stay on the semantic channel only).
        if (text.isEmpty()) return false
        if (RiskLabels.find(text) != null) return false
        val idTail = resourceId?.substringAfterLast('/')?.lowercase().orEmpty()
        if (idTail.isNotEmpty() && SENSITIVE_ID_WORDS.any { word -> idTail.contains(word) }) return false
        return true
    }

    /**
     * The control to press on the second channel, or null.
     *
     * [candidates] are the clickable nodes containing the tapped point, in any order. The smallest one that is
     * still under the area and height shares: an app that makes its whole screen one clickable wrapper would
     * otherwise answer the retry with the wrapper rather than the button, which navigates away instead of
     * pressing anything.
     *
     * Null when nothing qualifies — that is "the retry cannot be aimed", and the honest answer is to report the
     * no-effect rather than to tap a guess.
     */
    fun <T> pickTarget(
        candidates: List<Candidate<T>>,
        screenWidth: Int,
        screenHeight: Int,
    ): T? {
        if (screenWidth <= 0 || screenHeight <= 0) return null
        val maxArea = screenWidth.toLong() * screenHeight * MAX_AREA_SHARE_NUM / MAX_AREA_SHARE_DEN
        val maxHeight = screenHeight * MAX_HEIGHT_SHARE_NUM / MAX_HEIGHT_SHARE_DEN
        return candidates
            .filter { it.width > 0 && it.height > 0 }
            .filter { it.height <= maxHeight }
            .filter { it.width.toLong() * it.height <= maxArea }
            .minByOrNull { it.width.toLong() * it.height }
            ?.item
    }

    /** A clickable node containing the tapped point, clipped to the screen. */
    data class Candidate<T>(
        val item: T,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
    ) {
        val width: Int get() = (right - left).coerceAtLeast(0)
        val height: Int get() = (bottom - top).coerceAtLeast(0)
    }

    /** Ids that name a sensitive action even when the visible label does not. */
    private val SENSITIVE_ID_WORDS = setOf(
        "send", "submit", "pay", "payment", "checkout", "order", "delete", "remove", "confirm", "post",
        "publish", "transfer", "purchase", "unsubscribe",
    )

    /** 0.35 of the screen, as a fraction so the comparison is integer-exact. */
    private const val MAX_AREA_SHARE_NUM = 35
    private const val MAX_AREA_SHARE_DEN = 100

    /** 0.50 of the height. */
    private const val MAX_HEIGHT_SHARE_NUM = 50
    private const val MAX_HEIGHT_SHARE_DEN = 100
}
