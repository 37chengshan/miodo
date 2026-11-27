package dev.pocketagent.engine

import java.io.File

/**
 * W3b: what one run did, and what it cost, kept as data rather than as log lines.
 *
 * Two things are recorded and they answer different questions:
 *
 *  - the **timeline** — step, action, what effect it had, how long it took — answers "what happened?" when the
 *    owner comes back to a run that failed, or asks why it did not do what they meant;
 *  - the **usage** — tokens in and out, and the latency of each model call — answers "why is this expensive",
 *    which is the question that makes a loop with one model call per step affordable to reason about.
 *
 * Deliberately not a screenshot log: frames stay in S2's channel, and a run record full of PNGs is a run record
 * nobody can read or bound.
 *
 * Persistence is per session, capped, and written atomically — a run record is diagnostic data, so a truncated
 * one must never be the reason the app cannot start.
 */
class RunRecord(
    private val capEntries: Int = MAX_ENTRIES,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    /** One step, as the loop executed it. [effect] is the W1b verdict's wire name, or null when it was not judged. */
    data class Step(
        val index: Int,
        val action: String,
        val target: String?,
        val effect: String?,
        val durationMs: Long,
        val atMs: Long,
        /** Null unless this step was a model call, so a timeline can show where the waiting was. */
        val modelCall: ModelCall? = null,
    )

    /**
     * One model call: what it cost and how long it took.
     *
     * [cachedInputTokens] and [reasoningTokens] are kept because the provider reports them and they change what a
     * run costs: a cached prefix is cheaper, and reasoning tokens are billed output that the owner never sees. A
     * record that only kept a total would make both invisible.
     */
    data class ModelCall(
        val model: String,
        val tokensIn: Int,
        val tokensOut: Int,
        val latencyMs: Long,
        /** False when the provider did not report usage; a guessed 0 would be a lie about the bill. */
        val usageKnown: Boolean = true,
        val cachedInputTokens: Int = 0,
        val reasoningTokens: Int = 0,
    )

    private val steps = ArrayDeque<Step>()
    private val calls = ArrayDeque<ModelCall>()

    /** Appends a step, dropping the oldest when the cap is reached. */
    fun step(
        index: Int,
        action: String,
        target: String? = null,
        effect: String? = null,
        durationMs: Long = 0L,
        modelCall: ModelCall? = null,
    ): Step {
        val step = Step(index, action, target, effect, durationMs, clock(), modelCall)
        steps.addLast(step)
        modelCall?.let { calls.addLast(it) }
        while (steps.size > capEntries) steps.removeFirst()
        while (calls.size > capEntries) calls.removeFirst()
        return step
    }

    /** The timeline as it stands, oldest first. */
    fun timeline(): List<Step> = steps.toList()

    /** Token totals. [known] is false when any call's usage was not reported, so a total is never silently low. */
    data class Usage(val tokensIn: Int, val tokensOut: Int, val calls: Int, val known: Boolean) {
        val total: Int get() = tokensIn + tokensOut
    }

    fun usage(): Usage = Usage(
        tokensIn = calls.sumOf { it.tokensIn },
        tokensOut = calls.sumOf { it.tokensOut },
        calls = calls.size,
        known = calls.all { it.usageKnown },
    )

    /** Total wall time on model calls, which is where a slow run's time usually goes. */
    fun modelLatencyMs(): Long = calls.sumOf { it.latencyMs }

    // ---------------------------------------------------------------- persistence

    /**
     * One tab-separated line per step, after a header.
     *
     * Not JSON, on purpose. This module is pure JVM with no dependencies, and a hand-written JSON parser is
     * exactly the kind of code that looks fine and then mis-parses one escaped quote three months later. A tab is
     * not a legal character in any field here (they are action names, package ids and wire words), so a split is
     * unambiguous — and the format is diagnostic data read only by [parse], not a public interface.
     *
     * The header carries the version, so a future format change can refuse an old file instead of misreading it.
     */
    fun toJson(): String = buildString {
        append(VERSION_HEADER).append('\n')
        steps.forEach { s ->
            append(s.index).append('\t')
            append(clean(s.action)).append('\t')
            append(clean(s.target.orEmpty())).append('\t')
            append(clean(s.effect.orEmpty())).append('\t')
            append(s.durationMs).append('\t')
            append(s.atMs).append('\t')
            val c = s.modelCall
            if (c == null) {
                append("\t\t\t\t\t\t")
            } else {
                append(clean(c.model)).append('\t')
                append(c.tokensIn).append('\t')
                append(c.tokensOut).append('\t')
                append(c.latencyMs).append('\t')
                append(c.usageKnown).append('\t')
                append(c.cachedInputTokens).append('\t')
                append(c.reasoningTokens)
            }
            append('\n')
        }
    }

    /** Tabs and newlines cannot appear in a field; replacing them keeps the line count honest. */
    private fun clean(value: String): String = value.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')

    companion object {
        private const val VERSION = 1
        private const val VERSION_HEADER = "#run-record\tv$VERSION"

        /**
         * A cap on how many steps one session keeps.
         *
         * A loop can run for hundreds of steps; the record is for a person to read, and a thousand rows is already
         * more than anyone scrolls. The oldest go first.
         */
        const val MAX_ENTRIES = 500

        /**
         * Reads back a record written by [toJson].
         *
         * Null for anything whose header is not this version, or whose lines do not have the expected field count:
         * a truncated file is a file we do not have, and pretending otherwise would put invented steps in a
         * timeline someone is using to work out what went wrong.
         */
        fun parse(text: String): RunRecord? {
            val lines = text.lines()
            if (lines.firstOrNull()?.trim() != VERSION_HEADER) return null
            val record = RunRecord()
            for (line in lines.drop(1)) {
                if (line.isBlank()) continue
                val f = line.split('\t')
                if (f.size != FIELD_COUNT) return null
                val index = f[0].toIntOrNull() ?: return null
                val duration = f[4].toLongOrNull() ?: return null
                val at = f[5].toLongOrNull() ?: return null
                val call = if (f[6].isEmpty()) {
                    if ((7 until FIELD_COUNT).any { f[it].isNotEmpty() }) return null
                    null
                } else {
                    ModelCall(
                        model = f[6],
                        tokensIn = f[7].toIntOrNull() ?: return null,
                        tokensOut = f[8].toIntOrNull() ?: return null,
                        latencyMs = f[9].toLongOrNull() ?: return null,
                        usageKnown = f[10].toBooleanStrictOrNull() ?: return null,
                        cachedInputTokens = f[11].toIntOrNull() ?: return null,
                        reasoningTokens = f[12].toIntOrNull() ?: return null,
                    )
                }
                record.steps.addLast(
                    Step(
                        index = index,
                        action = f[1],
                        target = f[2].takeIf { it.isNotEmpty() },
                        effect = f[3].takeIf { it.isNotEmpty() },
                        durationMs = duration,
                        atMs = at,
                        modelCall = call,
                    ),
                )
                call?.let { record.calls.addLast(it) }
            }
            return record
        }

        private const val FIELD_COUNT = 13

        /**
         * Writes [record] for [sessionId], atomically.
         *
         * A temp file plus a rename: a crash mid-write leaves the previous record rather than half a file.
         */
        fun save(dir: File, sessionId: String, record: RunRecord): Boolean = runCatching {
            dir.mkdirs()
            val target = File(dir, "$sessionId.txt")
            val tmp = File(dir, "$sessionId.txt.tmp")
            tmp.writeText(record.toJson())
            if (!tmp.renameTo(target)) {
                target.delete()
                check(tmp.renameTo(target)) { "could not store $sessionId" }
            }
            true
        }.getOrDefault(false)

        /** Loads a session's record; a corrupt file is moved aside so it is kept but stops failing loads. */
        fun load(dir: File, sessionId: String): RunRecord? {
            val file = File(dir, "$sessionId.txt")
            if (!file.isFile) return null
            val parsed = parse(runCatching { file.readText() }.getOrDefault(""))
            if (parsed == null) {
                // Keep it, under a name that will not be read again: whoever debugs this needs the bytes.
                runCatching { file.renameTo(File(dir, "$sessionId.txt.corrupt-${System.currentTimeMillis()}")) }
            }
            return parsed
        }

        /** Every session id with a stored record, newest first. */
        fun sessions(dir: File): List<String> =
            dir.listFiles { f -> f.isFile && f.name.endsWith(".txt") }
                ?.sortedByDescending { it.lastModified() }
                ?.map { it.name.removeSuffix(".txt") }
                .orEmpty()
    }
}
