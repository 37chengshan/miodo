package dev.pocketagent.m0c.display

import android.view.Surface

/**
 * The video side of a virtual run: frames in, a `Surface` out.
 *
 * Splitting it this way keeps the safety rules testable. Decoding is platform work (MediaCodec) and
 * cannot run in a unit test; deciding *whether* frames may be decoded, how many surfaces are live,
 * and what a stop does can and must be tested.
 *
 * Rules this enforces:
 *  - a frame is only accepted while a surface is attached: an unattached stream has nowhere to draw
 *    and buffering it would be a leak;
 *  - only the newest surface is fed. Two windows can watch the same run (the floating window and the
 *    full-screen viewer); the platform decoder draws into one, so the most recently attached wins and
 *    the others are told to expect a picture only after they attach again;
 *  - [stop] is terminal for that stream instance: a run that ended must not paint after its result
 *    card, and a stale stream must never be reused with a new display id;
 *  - the frame rate is clamped between what the owner asked for and what the helper confirmed.
 */
class LiveVideoChannel(
    override val width: Int,
    override val height: Int,
    private val decoder: VideoDecoder,
    /** Frames per second the helper's encoder actually runs at, when known. */
    private val encoderFps: () -> Int = { 0 },
    /**
     * Monotonic milliseconds, for the release budget.
     *
     * `System.nanoTime` rather than `SystemClock`: this class is decided (and tested) on the JVM, where the Android
     * clock is not available; nanoTime is monotonic on both.
     */
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    /**
     * M01b: asks the helper for an immediate I frame.
     *
     * A fresh surface has no reference frames, so the decoder cannot draw until a key frame. The channel calls this
     * on every attach; the production wiring sends the helper's `keyframe` command. Defaulted so every existing
     * caller (and the fake channels in tests) is unchanged.
     */
    private val requestKeyFrame: () -> Unit = {},
) : LiveStreamContract {

    /** The platform decoder, kept behind an interface so the channel can be tested. */
    interface VideoDecoder {
        /** Prepares decoding into [surface]. Called once per attached surface. */
        fun configure(surface: Surface, width: Int, height: Int)

        /**
         * M01b: hands over the stream's SPS/PPS.
         *
         * Defaulted so decoders that need no parameter set (the fake ones, and any future non-H.264 codec) do not
         * have to implement it. Called before [configure] when a new surface attaches (so the decoder can use it as
         * `csd-0`), and after configure when the stream sends a config frame mid-run.
         */
        fun config(bytes: ByteArray) {}

        /** Feeds one access unit. Returns false when the decoder rejected it. */
        fun feed(bytes: ByteArray, presentationTimeUs: Long, keyFrame: Boolean): Boolean

        /** Releases the decoder's output; the surface itself belongs to the UI. */
        fun release()
    }

    @Volatile
    private var currentSurface: Surface? = null

    @Volatile
    private var stopped = false

    @Volatile
    private var fps: Int = 60

    private var configuredFor: Surface? = null

    /**
     * Serialises decoder configuration and release. [attach] runs on Main while [offer]/[pump] run on the stream
     * thread; both used to see "attached but not configured" and configure the same surface, and the second
     * MediaCodec was refused with "already connected" — on Main that took the whole app down.
     */
    private val decoderLock = Any()

    /** A surface the decoder could not be configured for; not retried on every frame. A new surface tries again. */
    private var failedFor: Surface? = null

    private enum class Configured { READY, FRESH, FAILED }

    private fun ensureConfigured(surface: Surface): Configured = synchronized(decoderLock) {
        if (configuredFor === surface) return@synchronized Configured.READY
        if (stopped || currentSurface !== surface || failedFor === surface) return@synchronized Configured.FAILED
        try {
            // M01b: the parameter set goes in before configure, so the decoder can use it as `csd-0` instead of
            // needing a separately queued codec-config buffer.
            latestConfig?.let { decoder.config(it) }
            decoder.configure(surface, width, height)
            configuredFor = surface
            Configured.FRESH
        } catch (refused: Exception) {
            // A decoder that cannot take this surface leaves the window on its still frame; it never crashes the app.
            // 11-22 (OCR): Exception, not RuntimeException — createDecoderByType's IOException comes through here too.
            configuredFor = null
            failedFor = surface
            runCatching { decoder.release() }
            Configured.FAILED
        }
    }

    /** M01b: the latest SPS/PPS handed over by the stream, kept for the next surface. */
    @Volatile
    private var latestConfig: ByteArray? = null

    /**
     * M01b: true from a new surface attach until a key frame has actually been accepted.
     *
     * A decoder without a reference frame cannot render a non-key picture; feeding one only wastes a buffer and
     * can produce a grey block. The channel drops those instead, and the requested key frame ends the wait.
     */
    @Volatile
    private var awaitingKeyFrame = false

    /**
     * M12a: the newest frame the decoder refused because it was not ready (all input buffers in use).
     *
     * One slot, not a queue: the next offer replaces it, and a newer frame is worth more than an older one when
     * the decoder is behind. [pump] retries it. Cleared on detach and stop, because a window that is gone must not
     * be handed a stale picture.
     */
    private data class Pending(val bytes: ByteArray, val presentationTimeUs: Long, val keyFrame: Boolean)

    @Volatile
    private var pending: Pending? = null

    private val offered = java.util.concurrent.atomic.AtomicLong()
    private val decoded = java.util.concurrent.atomic.AtomicLong()
    private val dropped = java.util.concurrent.atomic.AtomicLong()

    @Volatile
    private var lastReleaseDelayMs: Long = -1

    /** M12a's counters: offered / decoded / dropped, for the before-and-after measurement. Never screen content. */
    data class Stats(
        val offered: Long,
        val decoded: Long,
        val dropped: Long,
        /** Frames waiting for a retry; 0 or 1 by construction. */
        val pending: Int,
        /** How long the last detach/stop took between asking and releasing the codec, or -1 before any. */
        val releaseDelayMs: Long,
    )

    fun stats(): Stats = Stats(
        offered = offered.get(),
        decoded = decoded.get(),
        dropped = dropped.get(),
        pending = if (pending == null) 0 else 1,
        releaseDelayMs = lastReleaseDelayMs,
    )

    override fun attach(surface: Surface) {
        if (stopped) return
        if (currentSurface === surface) return
        currentSurface = surface
        // A new surface needs a fresh decoder configuration; the previous output is gone with it.
        if (ensureConfigured(surface) == Configured.FAILED) return
        // The decoder has no reference frames for this window: ask for an I frame and drop pictures until it arrives.
        awaitingKeyFrame = true
        requestKeyFrame()
    }

    /**
     * M01b: the stream's SPS/PPS. Kept for the next surface and handed to the running decoder when one is attached.
     *
     * A new parameter set also means the decoder needs a key frame before the next picture; the helper sends one
     * right after a config unit, so no extra command is needed here.
     */
    fun config(bytes: ByteArray) {
        if (bytes.isEmpty() || stopped) return
        latestConfig = bytes
        val surface = currentSurface
        if (surface != null) synchronized(decoderLock) { if (configuredFor === surface) decoder.config(bytes) }
        awaitingKeyFrame = true
    }

    override fun detach(surface: Surface) {
        if (currentSurface !== surface) return
        currentSurface = null
        // M12a: no old frame survives a detach. A window that is gone is not handed a stale picture, and the
        // slot itself must not outlive the surface it was meant for.
        forgetPending()
        awaitingKeyFrame = false
        synchronized(decoderLock) {
            // The decoder keeps a reference to the surface; without this a detached window would still
            // be painted into.
            configuredFor = null
            if (failedFor === surface) failedFor = null
            releaseNow()
        }
    }

    override fun setFps(fps: Int) {
        // Never above the encoder's real rate: asking for 120 on a 60 fps display only adds latency.
        val cap = encoderFps().takeIf { it > 0 } ?: Int.MAX_VALUE
        this.fps = fps.coerceIn(1, cap).coerceAtLeast(1)
    }

    /** The rate the UI should show in its own status line. */
    val effectiveFps: Int get() = fps

    /** True when a picture would be visible right now. */
    val drawing: Boolean get() = !stopped && currentSurface != null

    /**
     * Offers one access unit from the helper.
     *
     * Returns false when it was not decoded: no surface, the stream is stopped, or the decoder
     * refused it. Callers use the result to count real frames (the fps verdict must not count frames
     * that were never drawn).
     */
    fun offer(bytes: ByteArray, presentationTimeUs: Long, keyFrame: Boolean): Boolean {
        offered.incrementAndGet()
        if (stopped || bytes.isEmpty()) {
            dropped.incrementAndGet()
            return false
        }
        // M01b: a picture before the first key frame cannot be decoded (no reference frames). Drop it instead of
        // spending an input buffer on something the decoder will only reject or render grey.
        if (awaitingKeyFrame && !keyFrame) {
            dropped.incrementAndGet()
            return false
        }
        val surface = currentSurface
        if (surface == null) {
            // An unattached stream has nowhere to draw. Buffering would be a leak and a stale picture on the next
            // attach, so the frame is dropped and any older pending frame goes with it.
            forgetPending()
            dropped.incrementAndGet()
            return false
        }
        when (ensureConfigured(surface)) {
            Configured.READY -> Unit
            Configured.FRESH -> {
                awaitingKeyFrame = true
                requestKeyFrame()
            }
            Configured.FAILED -> {
                forgetPending()
                dropped.incrementAndGet()
                return false
            }
        }
        if (decoder.feed(bytes, presentationTimeUs, keyFrame)) {
            pending = null
            if (keyFrame) awaitingKeyFrame = false
            decoded.incrementAndGet()
            return true
        }
        // The decoder is not ready (all input buffers are in use). Keep only this newest frame; the older pending
        // one is worth less than the one just arrived.
        if (pending != null) dropped.incrementAndGet()
        pending = Pending(bytes, presentationTimeUs, keyFrame)
        return false
    }

    /**
     * Retries the newest frame the decoder refused, when it is ready again.
     *
     * Returns true when a frame was fed. This is the other half of latest-only: the slot holds at most one frame,
     * and the next offer replaces it rather than queueing behind it.
     */
    fun pump(): Boolean {
        val frame = pending ?: return false
        if (stopped) {
            forgetPending()
            dropped.incrementAndGet()
            return false
        }
        val surface = currentSurface
        if (surface == null) {
            forgetPending()
            dropped.incrementAndGet()
            return false
        }
        if (ensureConfigured(surface) == Configured.FAILED) {
            forgetPending()
            dropped.incrementAndGet()
            return false
        }
        if (!decoder.feed(frame.bytes, frame.presentationTimeUs, frame.keyFrame)) return false
        // A concurrent offer may have replaced the slot while the decoder read this one; clearing only this frame
        // keeps the newer frame where it belongs.
        if (pending === frame) pending = null
        if (frame.keyFrame) awaitingKeyFrame = false
        decoded.incrementAndGet()
        return true
    }

    /**
     * Stops painting. The run ended, the screen became sensitive or the helper died.
     *
     * Terminal: a stopped channel never draws again, so a late frame cannot appear after the result
     * card or after the owner's "I'll take over".
     */
    fun stop() {
        if (stopped) return
        stopped = true
        currentSurface = null
        awaitingKeyFrame = false
        forgetPending()
        synchronized(decoderLock) {
            configuredFor = null
            releaseNow()
        }
    }

    /** M12a: forgets the one pending frame and counts it as dropped, because it will never be drawn. */
    private fun forgetPending() {
        if (pending != null) {
            pending = null
            dropped.incrementAndGet()
        }
    }

    /**
     * Releases the decoder and records how long the call took.
     *
     * The contract is "within two seconds of detach/stop"; this class releases immediately, and the recorded delay
     * is what a device/test can assert against that budget. Keeping the timestamp also means a future deferred
     * release has a number to stay under, without changing this call site.
     */
    private fun releaseNow() {
        val requested = nowMillis()
        runCatching { decoder.release() }
        lastReleaseDelayMs = (nowMillis() - requested).coerceAtLeast(0L)
    }

    val isStopped: Boolean get() = stopped
}

/**
 * The shape [LiveVideoChannel] exposes to the UI. Declared here so the device layer does not depend
 * on the agent module; `agent.LiveStream` is wired to this by the session.
 */
interface LiveStreamContract {
    val width: Int
    val height: Int
    fun attach(surface: Surface)
    fun detach(surface: Surface)
    fun setFps(fps: Int)
}
