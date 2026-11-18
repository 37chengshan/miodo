package dev.pocketagent.appui.ui

/*
 * Debug-only helper, kept in main so the JVM can test it (the debug source set is not on the unit-test classpath).
 * Nothing in the app composes it; only ThinkingPreviewActivity does.
 */

/**
 * The preview's scripted reasoning, written a few characters at a time and reset after a pause.
 *
 * It has no clock of its own on purpose: [frame] is the only thing that moves it, so a caller that stops receiving
 * frames (the activity is behind another app) stops paying for it. A `delay()` loop cannot do that — a coroutine is
 * cancelled when its composition is disposed, not when the activity stops.
 */
internal class PreviewScript(private val script: String, private val emit: (String) -> Unit) {
    private var sent = 0
    private var lastPieceAt: Long? = null
    private var quietSince = 0L

    /** One frame at [nowMs] (the composition's frame time): advances at most one piece. */
    fun frame(nowMs: Long) {
        val last = lastPieceAt
        if (last == null) {
            // The first frame only starts the clock: nothing is written before the preview has been drawn once.
            lastPieceAt = nowMs
            quietSince = nowMs
            return
        }
        if (sent >= script.length) {
            if (nowMs - quietSince >= PAUSE_MS) {
                emit("")
                sent = 0
                lastPieceAt = nowMs
                quietSince = nowMs
            }
            return
        }
        if (nowMs - last < PIECE_MS) return
        val next = (sent + 3).coerceAtMost(script.length)
        emit(script.substring(0, next))
        sent = next
        lastPieceAt = nowMs
        if (sent >= script.length) quietSince = nowMs
    }

    private companion object {
        /** Three characters every 40 ms: a readable scripted stream, one piece per couple of frames. */
        const val PIECE_MS = 40L
        /** The pause before it starts over, so the loop is visible as a loop. */
        const val PAUSE_MS = 1_500L
    }
}
