package dev.pocketagent.agent

/**
 * The thought row's state transitions, as pure functions so they can be tested without Android.
 * One live row per send; it ends exactly once, whatever ends the plan (success, failure, stop).
 */
object ThoughtRows {

    /** Appends the live row a send starts with (empty text, no end). */
    fun start(rows: List<Row>, id: Long, startedAt: Long): List<Row> = rows + Row.Thought(id, "", startedAt, endedAt = null)

    /**
     * Grows the live row's text. An ended row is never rewritten: a callback already in flight when
     * the owner pressed Stop must not reopen a closed thought (THINK-FIX1 item 2).
     */
    fun withText(rows: List<Row>, id: Long, text: String): List<Row> =
        rows.map { if (it is Row.Thought && it.id == id && it.endedAt == null) it.copy(text = text) else it }

    /**
     * Ends the row (once). A row that already ended keeps its first end time, so a late duplicate
     * call cannot stretch "thought for N seconds".
     */
    fun end(rows: List<Row>, id: Long, endedAt: Long, text: String? = null): List<Row> =
        rows.map {
            if (it is Row.Thought && it.id == id) {
                if (it.endedAt != null) it
                else it.copy(text = if (!text.isNullOrEmpty()) text else it.text, endedAt = endedAt)
            } else {
                it
            }
        }

    /** Ends every still-live thought (used by stop(): nothing may stay "thinking" forever). */
    fun endAllLive(rows: List<Row>, endedAt: Long): List<Row> =
        rows.map { if (it is Row.Thought && it.endedAt == null) it.copy(endedAt = endedAt) else it }

    /**
     * The rows a session shows after opening history: nothing is live, and the text obeys the same
     * cap as a fresh thought (a restore path bypasses the codec's normalization).
     */
    fun normalizedForRestore(rows: List<Row>): List<Row> = rows.map {
        when {
            it is Row.Thought && it.endedAt == null -> it.copy(endedAt = it.startedAt, text = Row.Thought.capped(it.text))
            it is Row.Thought -> it.copy(text = Row.Thought.capped(it.text))
            else -> it
        }
    }

    /** The row's live state, for the UI: true while it has no end time. */
    fun isLive(row: Row.Thought): Boolean = row.endedAt == null
}
