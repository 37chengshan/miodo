/*
 * W4b: turning a successful run into a route, and a route plus values back into steps.
 *
 * Poki's recorder keeps the action a model sent plus the target it named (`Routines.swift`, `SkillStep` and the save
 * path around 900–1100). This app's loop submits through the engine and reports a verified line per step, so the
 * recording is derived from what the loop already emitted — which is also why recording needs no model.
 *
 * The parameterisation is the part with a real decision. Poki stores `params: [name: recordedValue]` and shows the
 * value in its memory page. This app **never keeps the value**: a recipient, a message body and a search term are
 * exactly what must not sit in a file the owner might send to someone, so the value is replaced by `{{name}}` at
 * record time and only the name is stored.
 *
 * Assigning a value to a field is deterministic and label-driven, never positional:
 *
 *   | the field's label reads            | the parameter | because |
 *   |------------------------------------|---------------|---------|
 *   | 搜索 / 查找 / search / 搜           | `query`       | the one variable a lookup task has |
 *   | 收件人 / 发给 / 联系人 / to / 送     | `recipient`   | who a send goes to |
 *   | anything else                      | `message`     | the body of a send |
 *
 * Order alone would not do: a task that only searches has one type step and a task that sends has two, so counting
 * would assign the body to `recipient` in the first case and be right only by luck.
 */
package dev.pocketagent.routines

/**
 * The values a plan supplies, by the parameter name a route refers to.
 *
 * A closed set rather than free-form: the names become the words a saved route shows the owner ("needs: 收件人,
 * 正文"), so a name nobody defined would be a label the UI has no word for.
 */
data class RoutineParameters(
    val recipient: String? = null,
    val message: String? = null,
    val query: String? = null,
) {
    val isEmpty: Boolean get() = recipient.isNullOrBlank() && message.isNullOrBlank() && query.isNullOrBlank()

    /** The values that are present, by the name a step refers to. Resolution order is [RoutineRecorder]'s. */
    fun values(): Map<String, String> = buildMap {
        recipient?.takeIf { it.isNotBlank() }?.let { put(NAME_RECIPIENT, it) }
        message?.takeIf { it.isNotBlank() }?.let { put(NAME_MESSAGE, it) }
        query?.takeIf { it.isNotBlank() }?.let { put(NAME_QUERY, it) }
    }

    companion object {
        const val NAME_RECIPIENT = "recipient"
        const val NAME_MESSAGE = "message"
        const val NAME_QUERY = "query"

        /** The parameter a field is for, from what the field reads. Public because the report and the UI need it. */
        fun parameterFor(label: String?): String {
            val text = label.orEmpty().lowercase()
            return when {
                FIELD_SEARCH.any { text.contains(it) } -> NAME_QUERY
                FIELD_RECIPIENT.any { text.contains(it) } -> NAME_RECIPIENT
                else -> NAME_MESSAGE
            }
        }

        private val FIELD_SEARCH = listOf("搜索", "查找", "搜一搜", "search", "query")
        private val FIELD_RECIPIENT = listOf("收件人", "发给", "发送给", "联系人", "to:", "recipient")
    }
}

/** A step's text with its parameter holes filled, plus the holes that could not be. */
data class FilledText(val text: String?, val missing: List<String>)

/**
 * Builds a route from one run's verified steps.
 *
 * The step lines are the loop's own (`tap:<label>`, `type:<label>`, `scroll:<forward>`, `back`), the same strings the
 * card already shows, so recording attaches to an existing event instead of adding one.
 */
object RoutineRecorder {

    /**
     * A route from [stepLines], or null when the run cannot become one.
     *
     * Refusals, each because a degraded route is worse than none: no steps (nothing to replay); every line unparsable
     * (the first replay would stop at step 0, and a route that cannot run should not be offered). Lines that are not
     * screen actions — `wait`, `done`, `ask` — are dropped: `done` is the run ending, and a replayed `wait` checks
     * nothing. `ask` is dropped for the same reason the replay refuses to guess: the question was answered by a
     * person in that conversation and there is no answer to replay.
     */
    fun record(
        stepLines: List<String>,
        name: String,
        appPackage: String,
        targetTitle: String,
        params: RoutineParameters,
        nowMs: Long,
        id: String,
    ): Routine? {
        // A route is one app's: with the opening dropped, the taps after it would be replayed in the app before it.
        if (stepLines.any { it.startsWith("open_app:") }) return null
        val available = params.values().toMutableMap()
        val steps = stepLines.mapNotNull { line -> stepOf(line, available) }
        if (steps.isEmpty()) return null
        // The name comes from the task title, and a task title says who the message was for ("给妈妈发消息"). Redacting it
        // is what makes "no value on disk" true of the whole file rather than of the steps alone; the redacted name also
        // tells the owner that this route is parameterised, which is what they need to know when they pick it.
        val displayName = redact(name.trim().ifEmpty { targetTitle.trim() }, params).take(80)
        return Routine(
            id = id,
            name = displayName,
            appPackage = appPackage,
            targetTitle = redact(targetTitle.trim(), params).take(80),
            steps = steps,
            params = steps.flatMap { it.parameters }.distinct(),
            createdAt = nowMs,
            updatedAt = nowMs,
        )
    }

    /**
     * One step line to one step.
     *
     * [available] is consumed as steps are built: a value is used by at most one type step, so a message body that
     * happens to read like a search term does not become both `query` and `message`. Removing as we go is what makes
     * the result independent of how many type steps the run had.
     */
    private fun stepOf(line: String, available: MutableMap<String, String>): RoutineStep? {
        val verb = line.substringBefore(':')
        val rest = line.substringAfter(':', "").trim()
        return when (verb) {
            "tap" -> RoutineStep(action = "tap", target = targetOf(rest))
            "long_press" -> RoutineStep(action = "long_press", target = targetOf(rest))
            "type" -> {
                val target = targetOf(rest)
                val name = RoutineParameters.parameterFor(target?.label ?: rest)
                // The value is taken off the map so no later type step can claim it; the step keeps only the hole.
                available.remove(name)
                RoutineStep(action = "type", target = target, text = "{{$name}}")
            }
            "scroll" -> RoutineStep(action = "scroll")
            // `scroll:forward` / `scroll:backward` both mean "scroll the content"; the direction is the loop's choice
            // on the screen it finds, and a recorded direction is a wager on layout.
            "scroll_to" -> RoutineStep(action = "scroll")
            "back" -> RoutineStep(action = "back")
            else -> null
        }
    }

    /**
     * The label a replay will look for.
     *
     * The loop's line carries the element's label, truncated with `…` when long. A truncated label is still a usable
     * key — it is a prefix of the real one — so the ellipsis is dropped and the lookup matches on containment.
     *
     * A line whose label was the role fallback ("node", "field") has no label to find, and the step keeps a null
     * target: a `type` with no target means "into whatever has focus", which is what the loop did, while a `tap` with
     * no target cannot be replayed at all and the replay stops there. Saying so is better than recording a target that
     * matches the wrong element.
     */
    private fun targetOf(label: String): RoutineTarget? {
        val cleaned = label.removeSuffix("…").trim()
        if (cleaned.isEmpty() || cleaned == "node" || cleaned == "field") return null
        // The line does not carry the role; blank means "any", which is what a label-only key is.
        return RoutineTarget(role = "", label = cleaned, identifier = null)
    }

    /**
     * [text] with every recorded parameter value replaced by its hole.
     *
     * Longest value first, so a recipient that is part of the body ("妈妈" inside "妈妈我晚点回") does not split the body
     * in the wrong place. The replacement names the parameter, so the owner reads `给{{recipient}}发消息` and knows what
     * the route will ask for.
     */
    fun redact(text: String, params: RoutineParameters): String {
        var out = text
        for ((name, value) in params.values().entries.sortedByDescending { it.value.length }) {
            out = out.replace(value, "{{$name}}")
        }
        return out
    }

    /**
     * The text of a step with [values] filled in, and the holes that had no value.
     *
     * A missing value is **not** substituted with a blank or with the recorded one (there is none): it is reported, so
     * a replay stops before typing an empty recipient into a send field.
     */
    fun fill(step: RoutineStep, values: Map<String, String>): FilledText {
        val template = step.text ?: return FilledText(null, emptyList())
        val missing = ArrayList<String>()
        val filled = RoutineStep.PARAMETER.replace(template) { match ->
            val name = match.groupValues[1]
            val value = values[name]
            if (value == null) {
                missing += name
                match.value
            } else {
                value
            }
        }
        return FilledText(filled, missing.distinct())
    }
}
