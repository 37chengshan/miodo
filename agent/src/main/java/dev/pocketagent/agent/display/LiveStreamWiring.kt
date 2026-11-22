package dev.pocketagent.agent.display

import dev.pocketagent.agent.LiveStream

/**
 * M01b: which run owns the live stream the UI is showing.
 *
 * A stream is a live socket and a decoder, so "publish it" and "who may see it" are the same question: if a stopped
 * or replaced run could publish a stream, the owner would be looking at the previous task's screen in the new task's
 * window. The rules, each with a test:
 *
 *  - **only the run whose progress is live may publish.** [isLive] is the session's own answer (`activeRunId ==
 *    runId`), asked at the moment of publication rather than at the moment the socket was opened — a start can take
 *    seconds, and a Stop during it must not leave a stream behind;
 *  - **a new run begins by ending the previous stream**, so the old picture cannot linger while the new display is
 *    being made;
 *  - **a failed open publishes nothing.** The UI keeps its still-frame path, and the failure is logged by the caller;
 *    it is never turned into a "connected but blank" stream.
 *
 * Pure JVM: the socket, reader and decoder are behind the `open` lambda, so the ownership rules are tested with fakes
 * (`EngineLiveStreamTest`).
 */
class LiveStreamWiring(
    /** Where the UI reads the stream; null means "no live picture". */
    private val publish: (LiveStream?) -> Unit,
    /** Whether [runId] is still the session's live run. */
    private val isLive: (runId: String) -> Boolean,
) {
    @Volatile
    private var runId: String? = null

    @Volatile
    private var stream: LiveStream? = null

    /** The stream currently published, or null. */
    val current: LiveStream? get() = stream

    /** The run that owns the published stream (or the one allowed to publish), or null. */
    val currentRunId: String? get() = runId

    /** A run starts. A stream from an older run is cleared before the new one can publish. */
    fun begin(runId: String) {
        val previous = this.runId
        if (previous != null && previous != runId) end(previous)
        this.runId = runId
    }

    /**
     * Opens and publishes a stream for [runId], or returns null.
     *
     * [open] is the production path (start the helper encoder, connect the socket, build the reader/decoder). It runs
     * only if the run is still live. A failure (null or a throw) publishes nothing and is the caller's to log.
     */
    fun startFor(runId: String, open: () -> LiveStream?): LiveStream? {
        if (this.runId != runId || !isLive(runId)) return null
        val opened = runCatching(open).getOrNull() ?: return null
        return if (publishFor(runId, opened)) opened else null
    }

    /**
     * Publishes an already-opened stream, when the run is still live.
     *
     * Returns false when the run was replaced or stopped while the socket was being opened; the caller must close the
     * stream it passed in, because this class never owns the resources.
     */
    fun publishFor(runId: String, stream: LiveStream): Boolean {
        if (this.runId != runId || !isLive(runId)) return false
        this.stream = stream
        publish(stream)
        return true
    }

    /** The run ended (or was stopped): clear the UI only if this run still owns it. */
    fun end(runId: String) {
        if (this.runId != null && this.runId != runId) return
        val hadStream = stream != null
        stream = null
        this.runId = null
        // A run that never published (a failed start) must not push a null over a newer run's state, and there is
        // nothing to clear when the UI already shows no stream.
        if (hadStream) publish(null)
    }
}
