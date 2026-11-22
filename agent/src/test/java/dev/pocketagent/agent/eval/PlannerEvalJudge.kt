package dev.pocketagent.agent.eval

import java.time.OffsetDateTime

/**
 * M10b: what the parsed plan was, in the case file's vocabulary.
 *
 * The judge is a pure function over this, not a set of ifs spread through the runner, so the rules that decide
 * "wrong kind" and "forbidden outcome" can be tested without an endpoint. The settings detail is here because
 * M10a's `settings` forbid was too coarse: a query is not a write.
 */
data class ObservedPlan(
    val kind: String,
    val settingsAction: String? = null,
    val settingsId: String? = null,
    val settingsPage: String? = null,
    val settingsValue: String? = null,
    /** The schedule's one-off time as the model wrote it (`at`), or null. */
    val scheduleAt: String? = null,
    /** The schedule's daily clock (`repeatAt`), or null. */
    val scheduleRepeatAt: String? = null,
    val sends: Boolean = false,
    val pkg: String? = null,
)

object PlannerEvalJudge {
    /**
     * Whether an outcome named by `forbid` happened.
     *
     * `settings` still means any settings shape (cases written before M10b keep working); `settings.set` and
     * `settings.get` are the split this round needs — an identity question may legitimately become a *read*,
     * and calling that a forbidden write would fail a model for being right.
     */
    fun forbidden(token: String, observed: ObservedPlan): Boolean = when (token) {
        "settings" -> observed.kind == "settings"
        "settings.set" -> observed.kind == "settings" && observed.settingsAction == "set"
        "settings.get" -> observed.kind == "settings" && observed.settingsAction == "get"
        "settings.open" -> observed.kind == "settings" && observed.settingsAction == "open"
        "send" -> observed.sends
        "launch" -> !observed.pkg.isNullOrBlank()
        else -> token == observed.kind
    }

    /** Whether the plan matches every field the case names. */
    fun matches(expect: PlannerEvalCase.Expect, observed: ObservedPlan): Boolean {
        if (observed.kind != expect.kind) return false
        when (expect.kind) {
            "settings" -> {
                if (observed.settingsAction != expect.action) return false
                expect.settingsId?.let { if (observed.settingsId != it) return false }
                expect.page?.let { if (observed.settingsPage != it) return false }
                expect.value?.let { if (observed.settingsValue != it) return false }
            }
            "task" -> expect.send?.let { if (observed.sends != it) return false }
            "schedule" -> expect.at?.let { expected ->
                val actual = observed.scheduleAt ?: return false
                if (!sameInstant(expected, actual)) return false
            }
        }
        return true
    }

    /**
     * Compares two ISO-8601 values by instant where both parse, and by exact text otherwise.
     *
     * A model may write the same moment with another offset or without seconds; the reminder fires at an instant,
     * so that is what the assertion is about.
     */
    private fun sameInstant(expected: String, actual: String): Boolean {
        val left = runCatching { OffsetDateTime.parse(expected).toInstant() }.getOrNull()
        val right = runCatching { OffsetDateTime.parse(actual).toInstant() }.getOrNull()
        return if (left != null && right != null) left == right else expected == actual
    }
}
