package dev.pocketagent.agent.display

import android.graphics.Bitmap
import dev.pocketagent.agent.LiveFrame
import dev.pocketagent.agent.Tap

/**
 * M01c: the still picture the live window falls back to, with the same run ownership rule as the video stream.
 *
 * Before this existed, `liveFrame` was exposed (VD S2) but never written: the window had no picture and, on the UI
 * side, was gated on a frame that could not exist. The rules here are the ones a picture of someone's screen needs:
 *
 *  - **only a virtual run may publish.** A main-screen run must never mirror the owner's own display into our
 *    window; [begin]'s `virtual` flag is what makes "no frame" structural rather than a caller's good intentions.
 *  - **a refused frame is never published.** The capture path already judges the screen once (`FrameSample.shareable`
 *    — FLAG_SECURE, sensitive fields, blocked apps); a refusal clears what is shown and stops there, before any
 *    decode. The control is checked *before* decoding, not after publishing (mutation test ①).
 *  - **only the live run may publish.** A capture from a stopped or replaced run is dropped at the gate; a new run
 *    starts by clearing the previous picture. [isLive] asks the session's own `activeRunId` at publication time
 *    (mutation test ②).
 *  - **a tap is shown once, on the frame after it.** The action submitter reports a completed coordinate tap; the
 *    next still carries it as a fraction, and it is consumed by that frame.
 *
 * Decoding happens on the caller's background thread and the state is guarded, so a stop can clear the UI while a
 * decode is in flight without either side seeing a torn value. Published bitmaps are never recycled here.
 */
class LiveFramePublisher(
    /** Where the UI reads the frame; null clears it. */
    private val publish: (LiveFrame?) -> Unit,
    /** Whether [runId] is still the session's live run. */
    private val isLive: (runId: String) -> Boolean,
    /** The PNG decoder; injectable so the rules are testable without the Android codec. */
    private val decode: (png: ByteArray, maxSide: Int) -> Bitmap? = LiveFrameDecoder::decode,
    private val maxSidePx: Int = LiveFrameDecoder.MAX_SIDE,
    /** U18: skips blank/solid virtual-display frames so an empty launcher frame never overlays the task card. */
    private val isBlank: (Bitmap) -> Boolean = LiveFrameDecoder::isBlankScreen,
) {
    private val lock = Any()
    private var runId: String? = null
    private var virtual = false
    private var displayWidth = 0
    private var displayHeight = 0

    /** The last completed coordinate tap, in screen fractions, waiting for the next picture. */
    private var lastTap: Tap? = null

    /** Monotonic across runs: the UI keys on it to restart a transition, and a reused number would not. */
    private var seq = 0L

    /** Whether a non-null frame is currently published. */
    private var shown = false

    /** The frame currently published, or null. For a test and for a host that wants to know. */
    @Volatile
    var current: LiveFrame? = null
        private set

    /**
     * A run starts. [virtual] is false for a run on the owner's own screen, where no frame is ever published.
     *
     * A previous run's picture is cleared here rather than left for its own late end() to clear, so the new task's
     * window cannot show the old screen for even one frame.
     */
    fun begin(runId: String, virtual: Boolean, displayWidth: Int, displayHeight: Int) {
        synchronized(lock) {
            // The previous run's picture was kept for its ended card ([end]); the next run takes it off the screen.
            if ((this.runId != null && this.runId != runId && shown) || current != null) publish(null)
            this.runId = runId
            this.virtual = virtual
            this.displayWidth = displayWidth
            this.displayHeight = displayHeight
            lastTap = null
            shown = false
            current = null
        }
    }

    /**
     * Publishes one still from [png] for [runId], or clears the picture when the frame was refused.
     *
     * [shareable] is the capture path's verdict for this screen. False means protected/sensitive: the shown frame is
     * cleared and nothing is decoded or published.
     */
    fun publishStep(runId: String, png: ByteArray?, shareable: Boolean, displayId: Int): Boolean {
        if (png == null) return false
        val tap: Tap?
        synchronized(lock) {
            if (!owns(runId) || !virtual) return false
            if (!shareable) {
                // The decision to refuse was made once, where the frame was captured; honour it before spending a
                // decode or putting anything in the window.
                clearLocked()
                return false
            }
            tap = lastTap
        }
        // Decode outside the state lock: it is the only slow part, and a stop/clear must not wait for it.
        val bitmap = decode(png, maxSidePx) ?: return false
        // U18/U19 (12-02): a blank or solid virtual-display frame (the empty launcher background, a black frame
        // between displays) is never published; the previous real frame stays, and the card's "last frame" is real.
        if (isBlank(bitmap)) return false
        synchronized(lock) {
            // The run may have ended while the decode ran; never publish a picture it no longer owns.
            if (!owns(runId) || !virtual) return false
            lastTap = null
            shown = true
            val frame = LiveFrame(bitmap, ++seq, displayId, tap)
            current = frame
            publish(frame)
            return true
        }
    }

    /**
     * Remembers a completed coordinate tap, in display pixels, for the next still.
     *
     * The frame's [Tap] is a fraction of the screen, so the ring lands in the same place on the downscaled picture
     * as on the phone. Node taps carry no coordinate (the engine resolves the element), so they are not reported.
     */
    fun recordTap(runId: String, xPx: Int, yPx: Int) {
        synchronized(lock) {
            if (!owns(runId) || !virtual || displayWidth <= 0 || displayHeight <= 0) return
            lastTap = Tap(
                x = (xPx.toFloat() / displayWidth).coerceIn(0f, 1f),
                y = (yPx.toFloat() / displayHeight).coerceIn(0f, 1f),
            )
        }
    }

    /** Clears the picture for [runId] (a protected screen, a take-over), when that run still owns it. */
    fun clear(runId: String) {
        synchronized(lock) { if (owns(runId)) clearLocked() }
    }

    /**
     * The run ended, so it no longer owns its picture. The last shareable frame is kept for the ended card ("the last
     * frame the agent saw", U19): the live window itself is only drawn while a task runs, and the next run's [begin]
     * clears it. A cleared picture (a protected screen, a take-over) is never resurrected here.
     */
    fun end(runId: String) {
        synchronized(lock) {
            if (!owns(runId)) return
            this.runId = null
            virtual = false
            lastTap = null
            shown = current != null
        }
    }

    private fun owns(runId: String): Boolean = this.runId == runId && isLive(runId)

    private fun clearLocked() {
        shown = false
        lastTap = null
        current = null
        publish(null)
    }
}
