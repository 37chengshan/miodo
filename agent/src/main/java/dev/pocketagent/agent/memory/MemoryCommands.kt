/*
 * W4a: recognising 记住… and 忘掉… in the owner's own sentence.
 *
 * No Mika file is the source of this: Mika's model calls a `remember` tool, and this app has no tool channel (one
 * planner call, one JSON answer). So the sentence has to be recognised *locally*, before the model is asked, and the
 * rules below are the price of doing that without a model:
 *
 *  - **the verb must open the sentence** (or follow a short prefix like 请/帮我/请帮我). 我记住了 and 记住密码
 *    inside a longer instruction are not requests to store something, and a task that opens an app to change a
 *    setting must never be turned into a memory by a word in it;
 *  - **what follows the verb must be a statement, not a question**: 记住…？ is the owner asking whether the app
 *    remembered, not asking it to remember;
 *  - **a one-character remainder is refused** (记住吗 is a question); a remainder that is only punctuation or a
 *    particle is refused too.
 *
 * The result is only ever a *candidate*: the caller stores it, and [SensitiveGate] can still refuse it. Recognition
 * being wrong in the safe direction (miss → the task is planned normally, exactly as before W4a) matters more than
 * being wrong in the unsafe direction (a task become a memory), so every ambiguity resolves to not a memory.
 */
package dev.pocketagent.agent.memory

import dev.pocketagent.memory.MemoryKind

/** What the owner asked the app to do with its memory. */
sealed interface MemoryCommand {
    /** Store [content]; [quote] is the sentence it came from, which the memory page shows. */
    data class Remember(
        val content: String,
        val quote: String,
        /**
         * The kind, from the shape of the request: 以后… / 默认… / 每次… is how the owner states a standing
         * preference, anything else is a fact. Not a semantic judgement — a word list, because words are what is
         * there.
         */
        val kind: MemoryKind,
    ) : MemoryCommand

    /** Forget whatever matches [query]. */
    data class Forget(val query: String, val quote: String) : MemoryCommand

    /** 忘掉吧 with nothing named: the caller asks which one, rather than deleting something at random. */
    data class ForgetUnnamed(val quote: String) : MemoryCommand
}

object MemoryCommands {

    /**
     * Verbs that ask for a store, longest first so the prefix matching is unambiguous.
     *
     * Chinese, because this app's UI is Chinese-first; English is accepted too since the owner may write in it.
     */
    /**
     * The command [text] asks for, or null when it is an ordinary sentence.
     *
     * A null answer is the default and the safe one: an ordinary sentence becomes a task exactly as it did before
     * this file existed.
     */
    fun parse(text: String): MemoryCommand? {
        val raw = text.trim()
        if (raw.isEmpty()) return null
        // A question is not a request to store: 你记住我说的了吗？ is asking, and 记住吗 is not a memory.
        if (MemoryWords.IS_QUESTION.any { raw.endsWith(it) }) return null

        val body = stripLeading(raw).trim()
        if (body.isEmpty()) return null

        rememberVerb(body)?.let { verb ->
            val rest = body.substring(verb.length).trim().trimStart(':', '：', ',', '，', '、', '—', '-', ' ').trim()
            // Nothing to store, or a single character that is only a particle: 记住啊 / 记住吧.
            val content = clean(rest)
            if (content.length < MIN_CONTENT) return null
            return MemoryCommand.Remember(content = content, quote = raw, kind = kindOf(content))
        }

        forgetVerb(body)?.let { verb ->
            val rest = body.substring(verb.length).trim().trimStart(':', '：', ',', '，', '、', '—', '-', ' ').trim()
            val query = clean(rest)
            return if (query.length < MIN_CONTENT) {
                MemoryCommand.ForgetUnnamed(raw)
            } else {
                MemoryCommand.Forget(query = query, quote = raw)
            }
        }
        return null
    }

    /**
     * Strips leading politeness prefixes *only when a verb follows them*, so 请打开设置 stays a task.
     *
     * Repeated rather than single-pass: 请帮我记住 is two prefixes (请, 帮我) and stripping only the longest one that
     * matches would leave 请帮我记住 unmatched when 帮我 is checked after 请. A comma after the prefix is skipped,
     * because "from now on, remember …" is how people write it.
     */
    private fun stripLeading(text: String): String {
        var body = text.trim()
        var changed = true
        while (changed) {
            changed = false
            for (prefix in MemoryWords.LEADING.sortedByDescending { it.length }) {
                if (!body.startsWith(prefix, ignoreCase = true)) continue
                // trim, then strip a separating comma, then trim again: "from now on, remember" leaves a space after
                // the comma, and an untrimmed space stops the verb from matching at position zero.
                val rest = body.substring(prefix.length).trim().trimStart(',', '，', ':', '：').trim()
                // Either a verb follows now, or another prefix does and a verb follows *it* (请帮我忘记). The
                // recursion is what makes two prefixes work; the guard is the body shrinking, so it terminates.
                if (rememberVerb(rest) != null || forgetVerb(rest) != null ||
                    MemoryWords.LEADING.any { rest.startsWith(it, ignoreCase = true) }
                ) {
                    body = rest
                    changed = true
                    break
                }
            }
        }
        return body
    }

    private fun rememberVerb(body: String): String? =
        MemoryWords.REMEMBER_VERBS.firstOrNull { body.startsWith(it, ignoreCase = true) }

    private fun forgetVerb(body: String): String? =
        MemoryWords.FORGET_VERBS.firstOrNull { body.startsWith(it, ignoreCase = true) }

    /**
     * Trailing particles and stray punctuation are not content.
     *
     * 记住我喜欢喝拿铁啊 → 我喜欢喝拿铁. The list is closed on purpose: guessing which Chinese character is a particle
     * would eventually eat a real word.
     */
    private fun clean(text: String): String {
        var out = text.trim()
        while (out.isNotEmpty()) {
            val last = out.last()
            when {
                last in MemoryWords.TRAILING_PUNCT -> out = out.dropLast(1).trimEnd()
                last in MemoryWords.TRAILING_PARTICLES && out.length > 1 -> out = out.dropLast(1).trimEnd()
                else -> return out
            }
        }
        return out
    }

    /**
     * Preference or fact, from the shape of the sentence.
     *
     * 以后/从此/每次/以后都/默认 mark a standing instruction; the alternative (ask a model) is not available on this
     * path, and being wrong here only changes which of two headers the line appears under — both are injected.
     */
    private fun kindOf(content: String): MemoryKind {
        val lower = content.lowercase()
        return if (MemoryWords.PREFERENCE_MARKERS.any { lower.contains(it) }) MemoryKind.Preference else MemoryKind.Fact
    }

    /** The shortest content worth storing: two characters, because one is a particle or a typo. */
    private const val MIN_CONTENT = 2

}
