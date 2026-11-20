package dev.pocketagent.resume

/*
 * Portions derived from Poki (AGPL-3.0) — deciding whether "continue" means a new task or an interrupted one.
 *
 *   Source:   https://github.com/poki/poki
 *   Commit:   1d27f30698d434d0170df49aef1e54029ecc6fdf
 *   Files:    native/ios-app/Poki/Sessions/SessionStore.swift — `enum ChatContinuation`
 *   Licence:  AGPL-3.0 (this repository's own licence), Copyright Poki authors
 *
 * Edits of substance, each stated where it happens:
 *   - Poki matches against saved sessions that carry a `continuationTask`; this app has one conversation, so the
 *     candidates are the interrupted runs themselves ([InterruptedRun]).
 *   - Poki's ordinal answer table ("第一个"/"the first one") is kept, and extended with the digits, because a phone
 *     keyboard puts 1/2/3 within reach and Poki's own table already accepts an integer string first.
 *   - the time-bound confirmation is added here (Poki asks for interruption only). A task whose goal names a
 *     deadline must not be silently resumed hours later: [Continuation.resumeNeedsConfirmation] is what the caller
 *     uses to ask "this one was for 3 o'clock — run it again?" instead of starting a run about the past.
 */

/** An interrupted run, as far as resuming is concerned. */
data class InterruptedRun(
    /** Its identity, so an answer can name one. */
    val id: String,
    /** The goal the owner gave, in their own words. */
    val goal: String,
    val startedAtMs: Long,
    val stoppedAtMs: Long,
    /** How many verified actions it got through before it stopped (shown so "continue" is not a blank promise). */
    val doneCount: Int = 0,
    /**
     * Whether the goal itself names a time ("at 3", "tomorrow morning", "before 18:00").
     *
     * A time-bound goal is the one case where continuing is not obviously right: the run was about a moment, and
     * that moment may be gone. The caller confirms before spending a run on it.
     */
    val timeBound: Boolean = false,
)

/** What a message like "continue" should do. */
sealed interface Continuation {
    /** Not a continuation request: an ordinary new task. */
    data object NewTask : Continuation

    /** Continue this interrupted run. */
    data class Resume(val run: InterruptedRun) : Continuation

    /**
     * The request was a continuation, but which one is not determined: [choices] are what to offer (newest first).
     * An empty list means there was nothing to continue, so the message is a new task.
     */
    data class Clarify(val choices: List<InterruptedRun>) : Continuation
}

/**
 * Poki's resolver, over this app's candidates.
 *
 * The three cases it distinguishes are the ones that actually come up: a bare "continue" when one task was
 * interrupted is that task; when several were, the owner must pick; and a "continue" with nothing interrupted is a
 * new task rather than an error.
 */
object ContinuationResolver {

    /** Phrasings that mean "pick up the last thing". Kept as Poki has them, plus the two this app's UI uses. */
    private val REQUESTS = listOf(
        "继续", "繼續", "接着", "接著", "接上", "恢复", "恢復", "继续做", "接着做", "接著做", "接着上次", "繼續上次",
        "continue", "resume", "carry on", "pick up", "go on", "keep going", "continue the task", "resume the task",
    )

    /**
     * A bare request: "continue", "继续", nothing else. Anything longer may still *name* a task, and is handled by
     * [resolve] as such rather than as a bare request.
     */
    private val GENERIC = setOf(
        "继续", "繼續", "接着做", "接著做", "继续任务", "繼續任務", "继续刚才的任务", "繼續剛才的任務", "继续上次的任务",
        "continue", "resume", "carry on", "go on", "keep going", "continue the task", "resume the task",
    )

    private val ORDINALS = mapOf(
        "第一个" to 1, "第一個" to 1, "第二个" to 2, "第二個" to 2, "第三个" to 3, "第三個" to 3,
        "the first one" to 1, "the second one" to 2, "the third one" to 3,
        "first" to 1, "second" to 2, "third" to 3,
    )

    /** The text as it is compared: trimmed, lower-cased, with typographic apostrophes and trailing punctuation gone. */
    fun normalize(text: String): String = text.lowercase()
        .replace('’', '\'')
        .replace('，', ',').replace('。', '.')
        .trim()
        .trim { it.isWhitespace() || !it.isLetterOrDigit() }

    /** Whether the message *starts* with a continuation request. */
    fun isRequest(text: String): Boolean {
        val n = normalize(text)
        if (n.isEmpty()) return false
        return REQUESTS.any { n == it || n.startsWith("$it ") }
    }

    /**
     * What [text] asks for.
     *
     * [choices] is what the previous clarification offered (empty when nothing was offered yet); naming one of them
     * by number or by its goal is how a phone answers a list without typing.
     */
    fun resolve(text: String, candidates: List<InterruptedRun>, choices: List<InterruptedRun> = emptyList()): Continuation {
        val request = normalize(text)
        val recent = candidates.sortedByDescending { it.stoppedAtMs }
        if (choices.isNotEmpty()) {
            val number = request.toIntOrNull() ?: ORDINALS[request]
            if (number != null) {
                val picked = choices.getOrNull(number - 1)
                return if (picked != null) Continuation.Resume(picked) else Continuation.Clarify(choices.take(5))
            }
            // The goal itself, in the owner's words: "继续 订明天的会议室".
            val named = choices.filter { request.contains(normalize(it.goal)) }
            if (named.size == 1) return Continuation.Resume(named.single())
        }
        if (!isRequest(text)) return Continuation.NewTask
        if (recent.isEmpty()) return Continuation.NewTask
        if (request in GENERIC) {
            // One interrupted task is unambiguous; several need a question. Never guess between two runs.
            return if (recent.size == 1) Continuation.Resume(recent.single()) else Continuation.Clarify(recent.take(5))
        }
        val named = recent.filter { request.contains(normalize(it.goal)) }
        if (named.size == 1) return Continuation.Resume(named.single())
        return Continuation.Clarify(recent.take(5))
    }

    /**
     * Whether resuming [run] needs a confirmation first.
     *
     * A time-bound goal is about a moment; if that moment is more than [STALE_MS] in the past, carrying on would
     * have the agent act on a deadline that already passed. The caller says which it is ("this one was for 3
     * o'clock, still run it?") and only a yes starts the run.
     */
    fun resumeNeedsConfirmation(run: InterruptedRun, nowMs: Long): Boolean =
        run.timeBound && nowMs - run.stoppedAtMs > STALE_MS

    /** How stale a time-bound interruption may be before the owner is asked. One hour: a lunch booking is not. */
    const val STALE_MS = 60L * 60 * 1000
}

/**
 * Whether a goal names a moment in time, which is what makes resuming it later not obviously right.
 *
 * Deliberately a small pattern, not a parser: it looks for the clock/date words a phone task's goal uses, in both
 * Chinese scripts and English. A false positive costs one confirmation ("this one was for 3 o'clock — still run
 * it?"), which is cheap; a false negative would have the agent quietly act on a deadline that has passed.
 */
object TimeBound {
    private val PATTERNS = listOf(
        // Chinese: at a clock time, a part of the day, or a deadline word.
        Regex("""\d{1,2}\s*[点時时]"""),
        Regex("""\d{1,2}:\d{2}"""),
        Regex("""今天|明天|后天|今早|今晚|明早|明晚|上午|下午|中午|早上|晚上|凌晨"""),
        Regex("""今天|明天|後天|今晚|明早|明晚|上午|下午|中午|早上|晚上|凌晨"""),
        Regex("""之前|以前|截止|截止时间|下班前|开会前|睡觉前"""),
        Regex("""之前|以前|截止|截止時間|下班前|開會前|睡覺前"""),
        // English: clock times, day words, deadline words.
        Regex("""\b\d{1,2}\s*(am|pm|a\.m\.|p\.m\.)\b""", RegexOption.IGNORE_CASE),
        Regex("""\b\d{1,2}:\d{2}\b"""),
        Regex("""\b(today|tomorrow|tonight|this morning|this afternoon|this evening|tonight)\b""", RegexOption.IGNORE_CASE),
        Regex("""\b(by|before|until|deadline)\b""", RegexOption.IGNORE_CASE),
    )

    fun contains(goal: String): Boolean = PATTERNS.any { it.containsMatchIn(goal) }
}
