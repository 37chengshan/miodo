package dev.pocketagent.agent

/**
 * The live reasoning text of one thought row (THINK).
 *
 * - Pieces arrive from the streaming listener as they are produced; the buffer keeps them in order.
 * - The row may update at most four times a second ([everyMs]); pieces in between are kept, not lost.
 * - The text stops at [Row.Thought.MAX_THOUGHT] characters and ends with an ellipsis, so a runaway
 *   model cannot grow the state (or the history file) without bound.
 */
class ThoughtBuffer(
    private val clock: () -> Long = System::currentTimeMillis,
    private val everyMs: Long = 250L,
) {
    private val builder = StringBuilder()
    private var truncated = false
    private var lastPublishedAt: Long? = null

    /** Adds [piece] and returns the text to show now, or null when it is not time to publish yet. */
    fun append(piece: String): String? {
        if (piece.isEmpty()) return null
        if (!truncated) {
            val room = Row.Thought.MAX_THOUGHT - Row.Thought.ELLIPSIS.length - builder.length
            if (piece.length <= room) {
                builder.append(piece)
            } else {
                builder.append(piece, 0, room.coerceAtLeast(0))
                truncated = true
            }
        }
        val now = clock()
        val last = lastPublishedAt
        if (last != null && now - last < everyMs) return null
        lastPublishedAt = now
        return text()
    }

    /** Everything kept so far, capped, with the ellipsis when it was cut. */
    fun text(): String = if (truncated) builder.toString() + Row.Thought.ELLIPSIS else builder.toString()
}
