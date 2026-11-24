package dev.pocketagent.m0c.ui

/**
 * The main-thread sequence the step bubble's pass-through is switched with, separated so the ordering is a test.
 *
 * VD-1124 E3. The service used to do three things on two threads: turn the window flag on (Main), then read a
 * generation token and acquire a hold (worker), and release on Main. This interleaving lost:
 *
 * ```
 * B: letThrough(true)          // flag on, no hold taken yet
 * A: put-back (Main)           // count is 0 → restore → flag off
 * B: acquire                   // now holds, but the flag is off: the gesture lands on a touchable bubble
 * ```
 *
 * [switchOn] is the whole fix: one Main task that (a) switches the flag if it is not already on, (b) acquires and
 * returns the token in the same task. Nothing can run between them, so there is no moment where the flag is on with
 * no holder, or a holder with the flag off.
 *
 * Every [GesturePassThrough] call here happens inside a task the caller executes on the main thread; the class never
 * touches the counter from a worker.
 */
class GesturePassThroughGate(
    private val inner: GesturePassThrough = GesturePassThrough(),
    /** Switch the window's touch flag; returns false when it must not step aside (a Review card). */
    private val setFlag: (Boolean) -> Boolean,
) {

    /** What a switch attempt produced. */
    sealed interface Opened {
        /** The bubble is out of the way; [token] is what [close] takes. */
        data class Held(val token: Int) : Opened

        /** The bubble must not step aside (a Review card), and no hold was taken. */
        data object Refused : Opened
    }

    /** For a test and a host that needs to know: whether a gesture currently holds the bubble. */
    val held: Int get() = inner.held
    val active: Boolean get() = inner.active

    /**
     * Must run ON THE MAIN THREAD, as one task.
     *
     * A caller that cannot guarantee that runs it through its own main handler; the point is that the flag and the
     * count change together, in one entry point.
     */
    fun switchOn(): Opened {
        // Only switch when nothing holds it: a second gesture joins the hold the first one took.
        if (!inner.active) {
            if (!setFlag(true)) return Opened.Refused
        }
        return Opened.Held(inner.acquireToken())
    }

    /** Must run ON THE MAIN THREAD, as one task. Restores the flag only when the last holder let go. */
    fun close(token: Int) {
        if (inner.release(token)) setFlag(false)
    }

    /** The timer: restores whatever was forgotten, and zeroes the count so the next gesture starts clean. */
    fun expire() {
        if (inner.expire()) setFlag(false)
    }
}
