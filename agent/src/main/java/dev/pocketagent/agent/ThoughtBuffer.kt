package dev.pocketagent.agent

/**
 * The live reasoning text of one thought row (THINK).
 *
 * - Pieces arrive from the streaming listener as they are produced; the buffer keeps them in order.
 * - A publish happens at most every [everyMs] (four a second by default). The first piece publishes at
 *   once, and a throttled piece is published at the next boundary by [nextFlushAt] rather than waiting
 *   for more reasoning that may never come (a model can spend 20 s on the answer alone).
 * - The text is capped by [ThoughtText], which counts UTF-8 bytes, keeps an exact fit intact, and adds
 *   the ellipsis only after a real cut (ASCII and Chinese pieces alike).
 * - Throttling reads [nanoTime] (monotonic): a wall-clock correction cannot stall the live row.
 */
class ThoughtBuffer(
    private val everyMs: Long = 250L,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    /**
     * Guards every field: [append] runs on the client's response worker, [flush] and [text] on the
     * session's dispatcher, and [close] on Stop — all three race by design.
     */
    private val gate = Any()

    private val builder = StringBuilder()
    private var truncated = false
    private var closed = false
    private var lastPublishedAt: Long? = null
    private var pendingSince: Long? = null

    /** Adds [piece] and returns the text to show now, or null when it is not time to publish yet. */
    fun append(piece: String): String? = synchronized(gate) {
        // After Stop nothing grows: the row was closed with the text it had (THINK-FIX1 item 2).
        if (closed || piece.isEmpty()) return null
        appendCapped(piece)
        publishIfDue()
    }

    /** Replaces a structured progress snapshot, retaining the same cap, throttle and Stop boundary. */
    fun replace(snapshot: String): String? = synchronized(gate) {
        if (closed) return null
        builder.setLength(0)
        truncated = false
        appendCapped(snapshot)
        publishIfDue()
    }

    private fun publishIfDue(): String? {
        val now = nanoTime()
        val last = lastPublishedAt
        if (last != null && now - last < everyMs * 1_000_000L) {
            if (pendingSince == null) pendingSince = now
            return null
        }
        return publish(now)
    }

    /**
     * Milliseconds until the next coalesced publish is due, or null when everything is published.
     * The session schedules one flush for this delay so a quiet stretch does not freeze the row.
     */
    fun millisUntilNextFlush(): Long? = synchronized(gate) {
        if (pendingSince == null) return null
        val last = lastPublishedAt ?: return 0L
        val dueAt = last + everyMs * 1_000_000L
        ((dueAt - nanoTime()) / 1_000_000L).coerceAtLeast(0L)
    }

    /** Publishes whatever is kept (the scheduled flush, and the end of the plan). */
    fun flush(): String = synchronized(gate) {
        pendingSince = null
        publish(nanoTime())
    }

    /** Everything kept so far, capped, with the ellipsis only when something was actually cut. */
    fun text(): String = synchronized(gate) { ThoughtText.text(builder, truncated) }

    /** Ends the buffer: no further piece is kept, and nothing is ever added to the closed text. */
    fun close() = synchronized(gate) {
        closed = true
        pendingSince = null
        Unit
    }

    private fun publish(now: Long): String {
        lastPublishedAt = now
        pendingSince = null
        return ThoughtText.text(builder, truncated)
    }

    private fun appendCapped(piece: String) {
        if (truncated) return
        if (!ThoughtText.append(builder, piece)) truncated = true
    }
}

/**
 * The one place the thought text is measured and cut (THINK-FIX1 item 7): UTF-8 bytes, not UTF-16
 * units, so Chinese counts the way the 8 KB budget means it; an exact fit stays intact; the ellipsis
 * is added only when something was actually dropped; a cut never splits a surrogate pair.
 */
object ThoughtText {

    /** Bytes, not characters: "8 KB" has to mean bytes for the history file too. */
    const val MAX_BYTES = Row.Thought.MAX_THOUGHT

    private val ELLIPSIS_BYTES = Row.Thought.ELLIPSIS.toByteArray(Charsets.UTF_8).size

    /**
     * Appends as much of [piece] as fits; false when something had to be dropped.
     *
     * The invariant is on the *finished* text: kept bytes + (ellipsis when cut) <= [MAX_BYTES]. So a
     * whole piece is appended whenever it fits, and when one does not, the tail of what is already
     * kept gives up exactly the ellipsis's bytes — the cut then costs nothing over the cap.
     */
    fun append(builder: StringBuilder, piece: String): Boolean {
        var kept = utf8Length(builder)
        if (kept + utf8Length(piece) <= MAX_BYTES) {
            builder.append(piece)
            return true
        }
        // Room left next to the ellipsis: what the builder may keep once this piece is cut short.
        val room = MAX_BYTES - ELLIPSIS_BYTES
        var index = 0
        while (index < piece.length) {
            val codePoint = piece.codePointAt(index)
            val charCount = Character.charCount(codePoint)
            val bytes = utf8LengthOf(codePoint)
            if (kept + bytes > room) break
            builder.append(piece, index, index + charCount)
            kept += bytes
            index += charCount
        }
        // Give the ellipsis's bytes back from the tail already kept, on a character boundary.
        while (kept + ELLIPSIS_BYTES > MAX_BYTES && builder.isNotEmpty()) {
            val last = builder.codePointBefore(builder.length)
            builder.setLength(builder.length - Character.charCount(last))
            kept -= utf8LengthOf(last)
        }
        return false
    }

    /** [text] capped on its own: exact fit untouched, a cut on a character boundary plus the ellipsis. */
    fun cap(text: String): String {
        val builder = StringBuilder()
        return if (append(builder, text)) text else builder.toString() + Row.Thought.ELLIPSIS
    }

    /** The text to show: unchanged when it fits, cut at a character boundary with the ellipsis. */
    fun text(builder: StringBuilder, truncated: Boolean): String = if (truncated) builder.toString() + Row.Thought.ELLIPSIS else builder.toString()

    fun utf8Length(text: CharSequence): Int {
        var bytes = 0
        var index = 0
        while (index < text.length) {
            val codePoint = Character.codePointAt(text, index)
            bytes += utf8LengthOf(codePoint)
            index += Character.charCount(codePoint)
        }
        return bytes
    }

    fun utf8LengthOf(codePoint: Int): Int = when {
        codePoint < 0x80 -> 1
        codePoint < 0x800 -> 2
        codePoint < 0x10000 -> 3
        else -> 4
    }
}
