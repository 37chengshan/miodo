package dev.pocketagent.m0c.display

import java.util.concurrent.atomic.AtomicInteger

/**
 * Who may use one virtual display, and when it stops being usable.
 *
 * A lease is bound to a display id, a lease id and the connection that created it. Everything the
 * app does on the virtual screen goes through this object, which is what makes the safety rules
 * expressible as code instead of conventions:
 *
 *  - **A stale lease can never touch a newer display.** Display ids are recycled by the platform, so
 *    "close display 4" from a finished task must not close the display 4 of the next one. Every
 *    command carries its lease id and is refused when the ids disagree.
 *  - **A dead helper invalidates the lease immediately.** The helper process owns the display; if it
 *    exits, the display is gone whether or not anyone told us. [onHelperExit] is therefore terminal,
 *    and every later command answers [State.DEAD].
 *  - **Closing is idempotent.** A task can exit through several paths at once (owner stop, error,
 *    process death); the display must be released exactly once and every caller must see success.
 *  - **Partial initialisation still cleans up.** A failure after the display exists must produce
 *    [State.FAILED] with the display released, never a half-usable lease.
 *
 * Pure and single-threaded by design: the device implementation serialises calls, and tests drive
 * every transition directly.
 */
class LeaseLifecycle(val leaseId: String, val displayId: Int) {

    enum class State {
        /** Created, helper not started yet. */
        CREATED,

        /** The helper answered with the display id and the display is usable. */
        READY,

        /** A close is in progress or finished; the display is released exactly once. */
        CLOSED,

        /** The helper went away (or a failed start rolled back); the display is gone. */
        DEAD,
    }

    private var state: State = State.CREATED
    private val closeCount = AtomicInteger(0)

    val current: State get() = state

    /** True only while the display may be used for launching, observing and streaming. */
    val usable: Boolean get() = state == State.READY

    /** True once the lease can never be used again, however it ended. */
    val terminal: Boolean get() = state == State.CLOSED || state == State.DEAD

    /** How many times [close] actually released something; the idempotency invariant. */
    val releases: Int get() = closeCount.get()

    /**
     * Marks the display ready. Only a lease that was created can become ready: a dead or closed
     * lease cannot be revived by a late reply from a helper.
     */
    fun markReady(): Boolean {
        if (state != State.CREATED) return false
        state = State.READY
        return true
    }

    /**
     * The helper exited or the connection dropped.
     *
     * Returns true when this call is what killed the lease, so the caller releases resources exactly
     * once. A helper that exits while the lease is already closed is not an error.
     */
    fun onHelperExit(): Boolean {
        if (terminal) return false
        state = State.DEAD
        return true
    }

    /**
     * Starts a close. Returns true when the caller owns the release.
     *
     * A closed or dead lease returns false: the display is already gone, and a second release could
     * hit a display id the platform has since reused.
     */
    fun beginClose(): Boolean {
        if (terminal) return false
        state = State.CLOSED
        closeCount.incrementAndGet()
        return true
    }

    /** A close that could not be performed (the shell was already gone): still terminal. */
    fun finishCloseWithoutRelease() {
        if (!terminal) {
            state = State.CLOSED
            closeCount.incrementAndGet()
        }
    }

    /** A start that failed after the display was created: released, and never usable. */
    fun failAfterCreation() {
        if (terminal) return
        state = State.DEAD
        closeCount.incrementAndGet()
    }
}

/**
 * Bounded bookkeeping for the frames a lease produced.
 *
 * The live window must never let a broken helper grow the app's memory: this keeps at most one frame
 * ("latest only") and refuses frames larger than the protocol allows. It also counts what arrived so
 * the fps verdict on the device has a number to read.
 */
class LatestFrameBuffer(private val maxBytes: Int = HelperProtocol.MAX_FRAME_BYTES) {

    /** A frame waiting to be handed to the decoder; [seq] grows with every accepted frame. */
    data class Frame(val bytes: ByteArray, val seq: Long, val keyFrame: Boolean, val receivedAtMillis: Long)

    private var latest: Frame? = null
    private var counter = 0L
    private var droppedTooLarge = 0

    val seq: Long get() = counter
    val dropped: Int get() = droppedTooLarge

    /**
     * Offers one frame. Oversized frames are dropped and counted; everything else replaces the
     * previous one, because only the newest picture is worth decoding.
     */
    fun offer(bytes: ByteArray, keyFrame: Boolean, nowMillis: Long): Boolean {
        if (bytes.isEmpty() || bytes.size > maxBytes) {
            droppedTooLarge++
            return false
        }
        counter++
        latest = Frame(bytes, counter, keyFrame, nowMillis)
        return true
    }

    /** Takes the newest frame, leaving the buffer empty. */
    fun take(): Frame? {
        val frame = latest
        latest = null
        return frame
    }

    /** Forgets everything (a new lease, a sensitive screen, a stopped stream). */
    fun clear() {
        latest = null
    }
}
