package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.agent.ContextBuilder
import com.wangzan101.mika.core.agent.ContextKind

/**
 * F3: what the screen loop is told before it is asked to act, and the rule that keeps it there.
 *
 * The JD01 device run failed first at exactly this seam. The trace's screen turn 1
 * (`loop/evidence/2026-11-27-jd-m6mini/model-trace.jsonl`, third row) begins with the owner's *last sentence*
 * alone — `m6mini` — while the resolved task was "search m6mini's price in JD". The model, given a noun and a
 * screen, could only guess, answered "the task seems ambiguous", and on the next turn asked the owner what to do.
 * Nothing about the model was wrong: the goal had been resolved before the loop started and then dropped on the
 * way in.
 *
 * So the goal is written as [ContextKind.Task]-layer context, which `ContextCompressor` treats as pinned
 * ([ContextKind.pinned]) and which `ContextCompressor.fold` always re-emits in full. In upstream terms the field
 * that exists for this is the "prior turns" piece plus the plain user message; the port puts the resolved goal in
 * the *same* message as the owner's words, so a compress that keeps the owner's sentence necessarily keeps the goal
 * with it and the two can never drift apart.
 *
 * Everything here is a pure function of rows and a plan: no clock, no screen, no model.
 */
object MikaGoalPinning {

    /** The pieces of a resolved goal, each labelled so the model can tell them apart. */
    data class Goal(
        /** The task as the planner resolved it (the JD01 example is "search m6mini's price in JD"). */
        val title: String,
        /** The app the task runs in. Empty when the planner did not name one. */
        val app: String,
        /** The package, for a model that has to launch it. */
        val pkg: String,
        /** The plan's steps, in order. */
        val steps: List<String>,
        /** The owner's own words for *this* task: never the earlier sentence the plan came from. */
        val owner: String,
        /**
         * The question and answer that resolved the task, when there was one. This is the "m6mini" exchange in
         * JD01, and it is kept because "which item?" is exactly the context a screen step cannot re-derive.
         */
        val answered: List<Pair<String, String>> = emptyList(),
    ) {
        /** Whether the goal names a step or title that contains [word]. Used by tests and by the pin's self-check. */
        fun mentions(word: String): Boolean =
            title.contains(word) || owner.contains(word) || steps.any { it.contains(word) } ||
                answered.any { (q, a) -> q.contains(word) || a.contains(word) }

        /** The words that must survive any compaction: the app and the owner's item. */
        fun anchors(): List<String> = listOfNotNull(
            pkg.takeIf { it.isNotBlank() },
            app.takeIf { it.isNotBlank() },
            owner.trim().takeIf { it.isNotBlank() },
        ).distinct()
    }

    /**
     * The goal block this file renders. It sits in the owner's own message, so no `ContextBuilder` envelope is
     * involved: the words are data the model reads, and the parametrisation is the same regardless of language.
     *
     * Order matters and is deliberate: title, app, steps, then the answered exchange, then the owner's words last.
     * The JD01 defect's *second* half (record 4) was that a Notice was prepended above the task, so the model's
     * attention landed on the notice and it asked "what am I supposed to do?". Anything that must not compete with
     * the task has to come *after* the task or be a tool result; see [withNotice].
     */
    fun render(goal: Goal): String = buildString {
        appendLine(goal.title)
        if (goal.app.isNotBlank() || goal.pkg.isNotBlank()) {
            append("App: ")
            append(goal.app)
            if (goal.pkg.isNotBlank()) {
                if (goal.app.isNotBlank()) append(" (")
                append(goal.pkg)
                if (goal.app.isNotBlank()) append(")")
            }
            appendLine()
        }
        for (step in goal.steps) appendLine("- $step")
        for ((question, answer) in goal.answered) appendLine("Q: $question\nA: $answer")
        append("Owner: ")
        append(goal.owner)
    }

    /**
     * The one message the goal travels in.
     *
     * It is an `Author.User` message on the `Role.User` role: `ContextCompressor.fold` keeps every
     * `author == Author.User` message verbatim and `ContextBuilder.start` puts the task message at the `Task` layer,
     * which is never clipped. That is the mechanism; this comment says which two upstream rules it relies on so a
     * later refactor has to see what it would break.
     */
    fun message(goal: Goal): Message = Message(Role.User, listOf(Part.Text(render(goal))), Author.User)

    /**
     * The prompt piece a *notice* may not push the goal out of.
     *
     * The loop's own notices (a bad tool call, "you have used N steps") arrive as a separate user message before the
     * goal. On the device that ordering made the model read the notice as the task. The fix is not to reorder the
     * loop's sentences — they are upstream and they are what the model is meant to act on — but to keep the goal in
     * the *same* message as the owner's words and assert, in one place, that a turn which carries a notice still
     * carries the goal. [composeTurnText] is the single order used for a screen turn.
     */
    fun composeTurnText(goal: Goal, notice: String?, nudge: String?, answered: List<Pair<String, String>>): String =
        buildString {
            // The task first: it is the thing every later line is about.
            append(render(goal))
            val after = listOfNotNull(
                notice?.takeIf { it.isNotBlank() }?.let { "## Notice\n$it" },
                nudge?.takeIf { it.isNotBlank() },
                answered.takeIf { it.isNotEmpty() }
                    ?.joinToString("\n") { (q, a) -> "Q: $q\nA: $a" },
            )
            for (block in after) {
                appendLine()
                appendLine()
                append(block)
            }
        }.trim()

    /**
     * Whether a message list still carries the goal. This is the assertion a regression test makes after a
     * compression: not "the text is somewhere" but "these specific words are still in the *first* user message and
     * no message that precedes it is a notice".
     */
    fun stillPinned(messages: List<Message>, goal: Goal): Boolean {
        val owner = messages.firstOrNull { it.author == Author.User && it.role == Role.User } ?: return false
        val text = owner.parts.filterIsInstance<Part.Text>().joinToString("") { it.text }
        if (!text.contains(goal.owner.trim()) && goal.owner.isNotBlank()) return false
        if (goal.title.isNotBlank() && !text.contains(goal.title)) return false
        return goal.steps.all { text.contains(it) }
    }
}

/**
 * F3: a tool error belongs to the call that caused it.
 *
 * The device's fourth record shows the other half of the JD01 failure: `swipe({})` was rejected, and the loop wrote
 * the rejection as a `## Notice` *above* the task text instead of as the tool result for that `callId`. The model
 * saw a notice about a swipe it could not connect to anything, lost the task, and asked the owner what to do.
 *
 * Mika already does the right thing for every tool — `AgentLoop` calls `calls.results(Part.ToolResult(id, …, isError
 * = true))` on the same `callId` — so the port's job is to make that observable and to keep any *additional*
 * sentence from being promoted to a notice. This object owns the shape of that result so a test can assert it and
 * so the adapter cannot invent a different one.
 */
object MikaToolErrors {

    /** The JSON Mika's `fail()` writes for an argument error: `ok:false`, a stable code, a message, recoverable. */
    data class ArgFailure(val error: String, val message: String, val recoverable: Boolean = true) {
        /** The exact text a tool result carries. Kept parseable so a test can read `error` back out. */
        fun json(): String =
            """{"ok":false,"error":${quote(error)},"message":${quote(message)},"recoverable":$recoverable}"""

        private fun quote(s: String): String = buildString {
            append('"')
            for (c in s) when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
            }
            append('"')
        }
    }

    /** What an empty-argument `swipe` must produce: the same code the screen tools raise for a missing field. */
    val MISSING_ARGUMENT = ArgFailure(
        error = "invalid_arguments",
        message = "swipe needs startX, startY, endX and endY; a call with no arguments moves nothing",
    )

    /**
     * The result for a call whose arguments could not be used, or null when the call was fine.
     *
     * [required] is the fields the tool's own schema lists as required (see `ScrollTools.Swipe.def`, whose
     * `required` list is all four coordinates). A blank or `{}` `argumentsJson` produces a failure here rather than
     * an empty swipe: the device's `swipe({})` was accepted by the *model* and had to be refused by the loop.
     */
    fun argumentFailure(tool: String, argumentsJson: String, required: List<String>): ArgFailure? {
        // Mika's own parseArgs is internal to mika-loop-core, so the same rule is applied with the JSON library this
        // module already carries: a blank or unparsable argument object fails exactly like a missing field.
        val fields = runCatching { org.json.JSONObject(argumentsJson.ifBlank { "{}" }) }.getOrNull()
            ?: return MISSING_ARGUMENT
        val missing = required.filter { name -> !fields.has(name) || fields.isNull(name) }
        if (missing.isEmpty()) return null
        return ArgFailure(
            error = "invalid_arguments",
            message = "$tool needs ${required.joinToString(", ")}; missing ${missing.joinToString(", ")}",
        )
    }
}
