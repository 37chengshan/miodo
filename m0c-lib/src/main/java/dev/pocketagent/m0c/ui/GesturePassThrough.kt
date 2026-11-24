package dev.pocketagent.m0c.ui

/**
 * How many of our gestures currently need the step bubble out of their way.
 *
 * VD-1124 review item 3. The service's first version used one delayed message as both the timeout and the
 * restore: a second gesture arriving before the first finished *removed* the first one's timeout, and then the
 * first `putBack` restored the bubble while the second gesture was still down — it became touchable mid-gesture and
 * could take the tap the loop meant for the page. A caller that never reached its `awaitResult` also left the
 * bubble hidden until the timer, and the timer was what overlapped.
 *
 * The rule here is a reference count with one timer:
 *  - acquire bumps the count and arms the timer;
 *  - release decrements, and only the release that brings it to zero restores the bubble;
 *  - the timer restores unconditionally and zeroes the count, so a forgotten release cannot leak;
 *  - releasing after the timer is a no-op, never a negative count.
 *
 * Pure, so these are unit tests rather than an emulator run. [OverlayHost] and [dev.pocketagent.m0c.M0cService]
 * are the only callers.
 */
class GesturePassThrough {

    private var holders = 0

    /**
     * Bumped whenever the window is restored (a release to zero, or the timeout).
     *
     * A release remembers the generation it was acquired in: a release from a gesture the timeout already cleared
     * belongs to an older generation and must not touch the next gesture's bubble. Without this, the sequence
     * "A acquires, timer expires, B acquires, A releases" quietly restored B's bubble — the exact overlap the
     * review asked about, reached from the other side.
     */
    private var generation = 0

    /** How many releases are outstanding; never negative. */
    val held: Int get() = holders

    /** True while the bubble must be out of the way. */
    val active: Boolean get() = holders > 0

    /**
     * One gesture starts. Returns whether the bubble must be switched to pass-through *now* (it was not already),
     * so the caller only touches the window when its state actually changes.
     */
    fun acquire(): Boolean {
        val was = holders
        holders++
        return was == 0
    }

    /**
     * Acquires and hands back the generation in one step.
     *
     * The two must not be two calls: a caller that reads the token first and acquires later can be interleaved by a
     * timeout, and its release then belongs to a generation that no longer exists. This is the only acquire the
     * service uses.
     */
    fun acquireToken(): Int {
        holders++
        return generation
    }

    /** The generation a caller must hand back in [release]; acquisitions in one stretch share it. */
    fun token(): Int = generation

    /**
     * One gesture finishes. Returns whether the bubble must be restored now.
     *
     * A release with nothing held (the timer already restored) answers false: restoring twice would race the next
     * gesture's acquire, which is exactly the overlap this class exists to prevent.
     */
    fun release(token: Int = generation): Boolean {
        if (token != generation) return false
        if (holders == 0) return false
        holders--
        if (holders == 0) {
            generation++
            return true
        }
        return false
    }

    /** The timeout fired: restore whatever is still held, and forget it. */
    fun expire(): Boolean {
        if (holders == 0) return false
        holders = 0
        generation++
        return true
    }
}
