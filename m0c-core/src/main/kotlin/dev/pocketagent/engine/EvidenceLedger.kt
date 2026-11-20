/*
 * Ported from Mika — https://github.com/wangzan101/Mika, commit 6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Original: core/src/main/kotlin/com/wangzan101/mika/core/verify/EvidenceLedger.kt,
 *             core/src/main/kotlin/com/wangzan101/mika/core/verify/Grounding.kt
 *   Apache-2.0, Copyright Mika authors. See NOTICE at the repository root.
 *
 * Changes from upstream: Mika's version feeds a verification *model* with excerpts, and its Grounding.kt is 533
 * lines of rules for that whole flow (citations, dates, unit arithmetic, ordinal stripping). This port keeps only
 * the part that is deterministic and cheap enough to run on every answer without a model call: quoted text and
 * notable numbers must appear in something the run actually read. That is the product decision here — a claim
 * the phone never showed is reported as unverified rather than sent to a second model to argue about.
 */
package dev.pocketagent.engine

/**
 * What this run actually read, in order, with where it came from.
 *
 * The purpose is single: an answer's claims can be checked against it afterwards. So each entry keeps the text,
 * the step it was read at and the place (package or window), and the whole thing is capped — a long run must not
 * grow without bound just because screens were read.
 *
 * Deliberately not a log of *actions*: an action that was typed proves nothing about what the screen said. Text
 * the assistant itself typed is excluded for the same reason — otherwise every answer would be "verified" by the
 * message it just composed.
 */
class EvidenceLedger(private val capChars: Int = STORE_CHARS) {

    /** One screen as it was read. [text] is the labels, joined the way they appeared. */
    data class Entry(
        val id: Int,
        val step: Int,
        val pkg: String?,
        val text: String,
        /** Wall-clock ms, for the timeline's ordering across steps. */
        val atMs: Long = 0L,
    )

    private val entries = ArrayDeque<Entry>()
    private var total = 0
    private var seq = 0

    /** Text the assistant typed into a field; never evidence for its own answer. */
    private val typed = mutableSetOf<String>()

    val all: List<Entry> get() = entries.toList()
    val isEmpty: Boolean get() = entries.isEmpty()

    /** Records one read. A blank or already-present screen is not stored again. */
    fun add(text: String, step: Int, pkg: String?, atMs: Long = 0L): Entry? {
        val cleaned = normalise(text)
        if (cleaned.isEmpty()) return null
        // The same screen read twice is one piece of evidence, not two: keeping both would make a claim look
        // better supported than it is.
        entries.firstOrNull { it.text == cleaned && it.pkg == pkg }?.let { existing ->
            return existing
        }
        val entry = Entry(++seq, step, pkg, cleaned, atMs)
        entries.addLast(entry)
        total += cleaned.length
        while (total > capChars && entries.size > 1) {
            total -= entries.removeFirst().text.length
        }
        return entry
    }

    /** Records text the assistant typed, so it can never verify its own answer. */
    fun noteTyped(text: String) {
        normalise(text).takeIf { it.isNotEmpty() }?.let { typed += it }
    }

    /**
     * The entries that support [answer], in the order they were read.
     *
     * An entry supports the answer when it contains at least one of the answer's checkable claims. Empty when the
     * answer makes no checkable claim — which is not a failure, it is an answer that asserts nothing about the
     * screen (a question back to the owner, say).
     */
    fun supporting(answer: String): List<Entry> {
        val claims = Grounding.claims(answer)
        if (claims.isEmpty()) return emptyList()
        return entries.filter { e ->
            val text = withoutTyped(e.text)
            claims.any { claim -> Grounding.appearsIn(claim, text) }
        }
    }

    /** The entries the answer's claims do **not** all appear in: empty when every claim is grounded. */
    fun ungrounded(answer: String): List<Grounding.Claim> {
        val claims = Grounding.claims(answer)
        if (claims.isEmpty()) return emptyList()
        val corpus = entries.map { withoutTyped(it.text) }
        return claims.filter { claim -> corpus.none { Grounding.appearsIn(claim, it) } }
    }

    /**
     * The entries with text that is allowed to verify an answer.
     *
     * This is the **only** way a caller should read evidence for verification: [Entry.text] is what was on
     * screen, which includes the field the assistant itself typed into, and checking a claim against that would
     * let every answer verify itself. Callers that show the raw screen (a timeline, a report) use [all].
     */
    fun checkable(): List<Entry> = entries.map { e ->
        val stripped = withoutTyped(e.text)
        if (stripped == e.text) e else e.copy(text = stripped)
    }.filter { it.text.isNotBlank() }

    /** A copy, so a caller can hold the ledger as it was at one moment (persistence, or a report). */
    fun snapshot(): List<Entry> = entries.toList()

    /** Restores a snapshot loaded from disk; ids are kept so a citation still points at the right step. */
    fun restore(saved: List<Entry>) {
        entries.clear()
        entries.addAll(saved)
        total = saved.sumOf { it.text.length }
        seq = saved.maxOfOrNull { it.id } ?: 0
    }

    private fun withoutTyped(text: String): String {
        if (typed.isEmpty()) return text
        // Line-level removal, not substring: a search result titled with the typed words is still evidence, while
        // the field that holds them is not.
        val lines = text.lines()
        val kept = lines.filterNot { line -> normalise(line) in typed }
        return if (kept.size == lines.size) text else kept.joinToString("\n")
    }

    private fun normalise(text: String) = text.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")

    companion object {
        /**
         * A safety cap on how much text one run keeps.
         *
         * A run that reads two hundred screens would otherwise hold a few megabytes for the rest of the session.
         * The oldest entries go first; the answer's claims are checked against what is left, and an old claim that
         * fell off is reported unverified rather than assumed.
         */
        const val STORE_CHARS = 200_000
    }
}
