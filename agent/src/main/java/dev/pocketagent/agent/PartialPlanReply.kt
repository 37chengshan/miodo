package dev.pocketagent.agent

/**
 * C1: the visible text of a plan request that is **still being written**.
 *
 * The old engine's planner asks for one JSON document, so the answer the owner will read is a *field* of a document
 * that has not closed yet: `reply` for an everyday answer, `clarify` for a question. The text therefore arrives the
 * moment the value starts, and the session can put it on screen while the rest of the document (a task, a settings
 * request) never becomes a sentence.
 *
 * What this deliberately does **not** do: interpret the document. It walks the one string value of `reply`/`clarify`
 * and stops. Everything else is [PlanContext]'s business (the planner's own parser), and a document that turns out to
 * be a task simply never had visible text.
 *
 * The two facts that make it correct rather than approximate:
 *
 *  - **a value is decoded, not sliced.** A `\u4f60` that is half-arrived is not yet a character, and printing its
 *    middle would show the escape itself. Decoding also means a task's `"steps"` array is never confused with an
 *    answer: only a top-level string under one of the two keys this file names is read.
 *  - **the field is bounded by its closing quote.** Once it closes, later fields cannot change it, so the last
 *    snapshot is the text the finished parse yields — asserted in `LlmPlannerReplyStreamTest`.
 */
object PartialPlanReply {

    /** The keys whose string value is the model *talking to the owner* rather than describing a task. */
    private val VISIBLE_KEYS = listOf("reply", "clarify")

    /**
     * The answer text [document] has so far, or null when it has none yet.
     *
     * Null — not `""` — because "nothing to show" and "the answer is empty" are different for the caller: the whole
     * visible value is `""` only for `{"reply":""}`, and there the row exists but stays blank.
     */
    fun visible(document: String): String? = findValue(document = document, key = null)

    internal fun thought(document: String): String? = findValue(document, "thought", rootOnly = true)

    /**
     * The value of the **last** `reply` or `clarify` member, decoded as far as it has arrived.
     *
     * A document wrapped in a Markdown fence is unwrapped first, because the prompt allows the model to fence its JSON
     * and `PlannerJson.parse` strips the same wrapper before parsing.
     */
    private fun findValue(document: String, key: String?, rootOnly: Boolean = false): String? {
        val body = unwrap(document)
        for (wanted in (key?.let { listOf(it) } ?: VISIBLE_KEYS)) {
            // The last occurrence wins: a repeated field must not show an earlier draft.
            val start = lastValueStart(body, wanted, rootOnly) ?: continue
            return decodeValue(body, start)
        }
        return null
    }

    /** Where the value of the last `"<wanted>"` key starts, after its opening quote, or null. */
    private fun lastValueStart(body: String, wanted: String, rootOnly: Boolean): Int? {
        val needle = "\"$wanted\""
        var from = 0
        var hit: Int? = null
        while (true) {
            val at = body.indexOf(needle, from)
            if (at < 0) break
            from = at + needle.length
            if (rootOnly && !isRootMember(body, at)) continue
            // The key must be a whole member name, not a suffix (`"replies"` is not `"reply"`) at the top level:
            // a nested object's `reply` is the same answer to a reader, but this walker is depth-blind, so the
            // check that it is a member name is what keeps `"replies"` out.
            val after = body.getOrNull(at + needle.length)
            if (after == null) continue
            if (!(after == ':' || after.isWhitespace())) continue
            val before = body.getOrNull(at - 1)
            if (before != null && before != '{' && before != ',' && !before.isWhitespace()) continue
            val colon = body.indexOf(':', from).takeIf { it >= 0 } ?: continue
            // Only whitespace may sit between the key and its colon; anything else means this is not a member.
            if (body.substring(from, colon).any { !it.isWhitespace() }) continue
            var i = colon + 1
            while (i < body.length && body[i].isWhitespace()) i++
            if (i >= body.length || body[i] != '"') continue
            // The opening quote is there but the value is not: this member is "about to have" a value, and the empty
            // string it decodes to would claim an answer exists.
            if (i + 1 >= body.length) continue
            hit = i + 1
        }
        return hit
    }

    /** A progress field inside metadata, a quoted document or a second response is not this request's progress. */
    private fun isRootMember(body: String, at: Int): Boolean {
        if (!body.startsWith("{")) return false
        var depth = 0
        var quoted = false
        var escaped = false
        for (i in 0 until at) {
            val c = body[i]
            if (quoted) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') quoted = false
            } else when (c) {
                '"' -> quoted = true
                '{', '[' -> depth++
                '}', ']' -> { depth--; if (depth <= 0) return false }
            }
        }
        return depth == 1 && !quoted
    }

    /**
     * The decoded text of the JSON string whose content starts at [start], as far as it has arrived.
     *
     * Decoding is done by hand rather than by `org.json`: a parser needs the closing quote (or reports the value as
     * malformed), and the whole point here is the half-arrived value. Only the escapes JSON can hold are handled, and
     * an incomplete one stops the text — the alternative is printing a backslash at the owner.
     */
    private fun decodeValue(body: String, start: Int): String {
        val out = StringBuilder()
        var i = start
        while (i < body.length) {
            val c = body[i]
            if (c == '"') return out.toString()
            if (c != '\\') {
                out.append(c)
                i++
                continue
            }
            // An escape: enough of it must have arrived to mean a character.
            val escape = body.getOrNull(i + 1) ?: return out.toString()
            when (escape) {
                '"' -> { out.append('"'); i += 2 }
                '\\' -> { out.append('\\'); i += 2 }
                '/' -> { out.append('/'); i += 2 }
                'b' -> { out.append('\b'); i += 2 }
                'f' -> { out.append('\u000C'); i += 2 }
                'n' -> { out.append('\n'); i += 2 }
                'r' -> { out.append('\r'); i += 2 }
                't' -> { out.append('\t'); i += 2 }
                'u' -> {
                    val hex = body.substring(i + 2, minOf(i + 6, body.length))
                    // A partial `\uXXXX` is not a character yet: show what is whole and stop.
                    if (hex.length < 4) return out.toString()
                    val code = hex.toIntOrNull(16) ?: return out.toString()
                    i += 6
                    if (code in 0xD800..0xDBFF) {
                        // A high surrogate needs its pair; until the low one is whole, the emoji is not a character.
                        val lowHex = body.getOrNull(i + 1)?.let { if (body[i] == '\\' && it == 'u') body.substring(i + 2, minOf(i + 6, body.length)) else null }
                        val low = lowHex?.takeIf { it.length == 4 }?.toIntOrNull(16)
                        if (low == null || low !in 0xDC00..0xDFFF) return out.toString()
                        out.append(code.toChar()).append(low.toChar())
                        i += 6
                    } else {
                        out.append(code.toChar())
                    }
                }
                // Not a JSON escape. Keep the backslash: the document is not JSON, and the text is the model's own.
                else -> { out.append(c); i++ }
            }
        }
        return out.toString()
    }

    /**
     * [document] with a Markdown fence and leading whitespace removed.
     *
     * The prompt lets the model fence its JSON, and `PlannerJson.parse` strips the same wrapper before parsing — so a
     * stream must too, or the first thing the owner would read is ```json.
     */
    private fun unwrap(document: String): String {
        val body = document.removePrefix("\uFEFF").trimStart()
        if (!body.startsWith("```")) return body
        // Drop the fence line itself (` ``` `, ` ```json `, which may be followed by spaces) and keep the rest. A
        // fence whose newline has not arrived yet has no body, so there is nothing to show.
        val lineEnd = body.indexOf('\n')
        if (lineEnd < 0) return ""
        return body.substring(lineEnd + 1)
    }
}

/** Planning progress has its own source channel; neither a title nor raw reasoning is a progress field. */
object PartialPlanThought {
    fun visible(document: String): String? = PartialPlanReply.thought(document)
}
