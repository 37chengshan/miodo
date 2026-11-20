/*
 * Ported from Poki — https://github.com/poki/poki, commit 1d27f306
 *   Original: native/ios/PokiCore/Sources/PokiCore/Actions.swift (scroll_to, wait_until) and
 *             native/ios/PokiCore/Sources/PokiCore/Computer.swift (the read-swipe-read loop)
 *   AGPL-3.0. Logic only; the Swift was rewritten for Android.
 * See NOTICE at the repository root.
 */
package dev.pocketagent.engine

/**
 * Looking for something that is not on screen yet, and waiting for something to appear.
 *
 * The rule that matters in both: **never act on a screen you did not read after the last move**. A swipe that is
 * followed by a tap "where the thing should be" is a tap on an animation; a wait that returns as soon as its
 * deadline expires is a report about the clock rather than about the phone. So both of these are loops of
 * read → decide → act, and both stop for a stated reason rather than by falling off the end.
 *
 * Pure: the caller does the reads and the swipes, this decides what they mean.
 */
object ScreenSearch {

    /** What a search step decided. */
    sealed interface Step {
        /** The text is on screen: stop looking. */
        data class Found(val detail: String? = null) : Step

        /** Read again after a swipe. */
        data class Swipe(val direction: Direction) : Step

        /** Stop and report: the thing was not found, with the reason. */
        data class GaveUp(val reason: Reason) : Step
    }

    enum class Direction { DOWN, UP }

    /** Why a search stopped without finding anything. */
    enum class Reason {
        /** The budget of swipes is spent. */
        OUT_OF_SWIPES,

        /** The last swipe produced the same screen: the list has ended, and more swipes will not help. */
        SCREEN_DID_NOT_MOVE,

        /** The screen could not be read, so the search cannot be aimed. */
        UNREADABLE,

        /** A `wait_until` ran out of time. Distinct from [OUT_OF_SWIPES]: nothing was scrolled. */
        TIMED_OUT,
    }

    /**
     * One swipe of a `scroll_to`.
     *
     * [found] is whether the text is on the screen just read — the read happens *before* this call, which is what
     * makes "read, then decide" the shape of the loop rather than something a caller has to remember.
     *
     * The end-of-list signal is a screen identical to the previous one. Swiping further is how a scroll search
     * spends its whole budget on an already-ended list and then reports "not found" after twenty pointless
     * gestures; stopping at the first repeated screen says the same thing in one.
     */
    fun scrollTo(
        found: Boolean,
        screenSignature: String?,
        previousSignature: String?,
        swipesUsed: Int,
        maxSwipes: Int = MAX_SWIPES,
        direction: Direction = Direction.DOWN,
    ): Step {
        if (found) return Step.Found()
        if (screenSignature == null) return Step.GaveUp(Reason.UNREADABLE)
        if (screenSignature == previousSignature) return Step.GaveUp(Reason.SCREEN_DID_NOT_MOVE)
        if (swipesUsed >= maxSwipes) return Step.GaveUp(Reason.OUT_OF_SWIPES)
        return Step.Swipe(direction)
    }

    /** How many swipes a `scroll_to` may spend. Poki's default is small for the same reason: a long list is a
     *  search problem, not something to brute-force through a phone's touch screen. */
    const val MAX_SWIPES = 12

    /**
     * One poll of a `wait_until`.
     *
     * [wantsPresence] is `wait for it` (true) or `wait for it to go away` (false). [sawIt] is the previous poll's
     * answer, which is what makes a "gone" wait different from a "never appeared" wait: if it was never there,
     * "it is gone" is true from the first read and the wait succeeds immediately, which is what the owner asked
     * for ("wait until the spinner is gone" on a screen with no spinner is satisfied).
     *
     * Time is passed in, not read: the deadline decision belongs to whoever is polling, and a clock read inside
     * here would make the test's timing decisions untestable.
     */
    fun waitUntil(
        satisfied: Boolean,
        elapsedMs: Long,
        timeoutMs: Long,
    ): Step {
        if (satisfied) return Step.Found()
        if (elapsedMs >= timeoutMs) return Step.GaveUp(Reason.TIMED_OUT)
        // Not satisfied and still in time: read again. There is no "swipe" here, so the step is the same
        // "read again" as a scroll's swipe, which is what keeps the caller's loop one shape.
        return Step.Swipe(Direction.DOWN)
    }

    /**
     * Whether a screen is still changing, from two signatures.
     *
     * `wait_until: {settled: true}` is this: the same screen twice in a row means the animation finished. One
     * repeat is Poki's own threshold, and it is enough because a screen that moved between two consecutive reads
     * a few hundred milliseconds apart is not settled.
     */
    fun settled(previousSignature: String?, currentSignature: String?): Boolean =
        previousSignature != null && currentSignature != null && previousSignature == currentSignature
}
