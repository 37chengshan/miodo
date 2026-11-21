/*
 * Ported from Mika, commit 6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Project: wangzan101/Mika — https://github.com/wangzan101/Mika
 *   Sources: core/src/main/kotlin/com/wangzan101/mika/core/vision/Locator.kt (the send-or-not rules and the
 *            "vision only, check the effect" hedge), core/src/main/resources/prompts/roles/locate.md
 *   Apache-2.0, Copyright Mika authors. See third_party/mika/LICENSE and NOTICE.
 *
 * Changes from upstream:
 *  - package moved to dev.pocketagent.agent.vision
 *  - Mika's `ScreenPort`/`TreeQuality` replaced by the two facts this decision needs (the tree's adequacy and the
 *    OCR result), because both already exist in this repo and a second abstraction would only be a place for them
 *    to disagree
 *  - the privacy half is stricter here: Mika's rule is "the picture may go to a vision model", while this app's is
 *    "the picture may go unless the screen is protected" (tt 2026-11-20, VD-INTEGRATION S2 amendment), and the
 *    protected case is checked *before* anything else so a missing tree can never be a reason to send
 */
package dev.pocketagent.agent.vision

/**
 * Whether this screen's picture may be sent to a vision model — the whole decision, with no Android in it.
 *
 * Two questions, and the order is the point:
 *
 *  1. **May this screen be photographed at all?** A protected screen is never sent, whatever else is wrong with
 *     it. This is checked first so "the tree was empty" can never become a reason to send a password page: a
 *     missing tree is exactly what a protected screen looks like.
 *  2. **Is it worth sending?** Sending a screenshot costs money and hands the owner's screen to a third party, so
 *     it happens only when the two cheap channels have both failed: the accessibility tree could not describe the
 *     screen *and* OCR could not find the text that was asked for. When either of them could answer, nothing is
 *     sent.
 *
 * [Verdict.Skip] carries the reason so the caller can report the existing handback word instead of inventing one.
 */
object VisionGate {

    /** What is known about the screen before any picture leaves the phone. */
    data class Facts(
        /**
         * Whether this screen is one a picture may never be taken of.
         *
         * Fed by the existing detection — the OCR fallback's `protected` flag, which is FLAG_SECURE plus the app's
         * own sensitive screens — and not re-derived here: two places deciding what a sensitive screen is would
         * eventually disagree, and the disagreement would be a leak.
         */
        val protectedScreen: Boolean,
        /** Whether the accessibility tree described the screen well enough to act on. */
        val treeAdequate: Boolean,
        /** The text that was being looked for, when the loop had one. */
        val wanted: String?,
        /** What OCR read off the picture, in order. */
        val ocrLines: List<String>,
        /** The owner's switch. Off means nothing is ever sent, whatever else is true. */
        val enabled: Boolean,
    )

    /** What to do with this screen. */
    sealed interface Verdict {
        /** Nothing may be sent, and here is the reason to report. */
        data class Skip(val reason: Reason) : Verdict

        /** Send the picture; the cheap channels could not answer. */
        data object Send : Verdict
    }

    /** Why nothing was sent. Each one is a different thing for the owner to understand. */
    enum class Reason {
        /** The owner turned the switch off. */
        DISABLED,

        /** A protected screen: never sent, whatever else is unknown about it. */
        PROTECTED,

        /** The tree described the screen; there was no need to spend a picture on it. */
        TREE_SUFFICIENT,

        /** OCR found what was asked for; again, no picture needed. */
        OCR_SUFFICIENT,
    }

    fun decide(facts: Facts): Verdict = when {
        // Order matters: the switch, then the privacy rule, then "was it needed at all".
        !facts.enabled -> Verdict.Skip(Reason.DISABLED)
        // Before any consideration of whether it would help. A protected screen whose tree is empty looks exactly
        // like a screen worth photographing, which is why this cannot come later.
        facts.protectedScreen -> Verdict.Skip(Reason.PROTECTED)
        facts.treeAdequate -> Verdict.Skip(Reason.TREE_SUFFICIENT)
        // OCR counts as sufficient only when it actually found the thing: "OCR ran and saw words" is not the same
        // as "OCR answered the question", and the difference is a screenshot.
        found(facts.wanted, facts.ocrLines) -> Verdict.Skip(Reason.OCR_SUFFICIENT)
        else -> Verdict.Send
    }

    /**
     * Whether OCR already found what was being looked for.
     *
     * With no wanted text there is nothing OCR could have answered, so it never counts as sufficient — a loop with
     * no question is exactly the case that needs a look.
     */
    private fun found(wanted: String?, lines: List<String>): Boolean {
        val needle = wanted?.trim()?.lowercase().orEmpty()
        if (needle.isEmpty()) return false
        return lines.any { it.lowercase().contains(needle) }
    }
}
