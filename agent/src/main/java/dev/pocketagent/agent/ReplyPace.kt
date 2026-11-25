package dev.pocketagent.agent

/** How a streamed reply came, for the log: lengths and times only, never its words. */
internal class ReplyPace(private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private val started = clock()
    private var last = started
    private var longestQuiet = 0L
    private var longestQuietAt = 0L
    private var thought = 0
    private var wrote = 0

    @Synchronized
    fun thought(piece: String) {
        thought += piece.length
        heard()
    }

    @Synchronized
    fun wrote(piece: String) {
        wrote += piece.length
        heard()
    }

    private fun heard() {
        quietUntil(clock())
        last = clock()
    }

    private fun quietUntil(now: Long) {
        if (now - last > longestQuiet) {
            longestQuiet = now - last
            longestQuietAt = last - started
        }
    }

    fun elapsed(): Long = clock() - started

    @Synchronized
    fun line(): String {
        val now = clock()
        quietUntil(now)
        return "ms=${now - started} thought=$thought wrote=$wrote quiet=$longestQuiet at=$longestQuietAt end=${now - last}"
    }
}
