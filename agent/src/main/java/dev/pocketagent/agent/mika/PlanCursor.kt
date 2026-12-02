package dev.pocketagent.agent.mika

/**
 * Which plan step a tool call is working on, read from the call's own `reason` (tt 11-30).
 *
 * The planner writes the steps (open Settings, tap the search box at the top, type Bluetooth) and the model names the
 * same step in each call's reason. Counting tool calls ticked steps that never happened; never moving left the card on
 * step 1 for a whole run. This moves forward only, and only on verified screen/action progress.
 */
/**
 * Real tool execution evidence used by [PlanCursor.advanceVerified] so checklist items are ticked only when
 * something actually succeeded on screen (never on a refused call, a no-op tap, or an unverified model claim).
 */
internal data class StepEvidence(
    val tool: String,
    val succeeded: Boolean,
    val effectKind: String? = null,
    val reason: String? = null,
    val actionText: String? = null,
    val screenText: String? = null,
)

internal object PlanCursor {
    private val WRITE_TOOLS = setOf(
        "phone_tap",
        "phone_type_text",
        "phone_clear_text",
        "phone_scroll",
        "phone_swipe",
        "phone_gesture",
        "phone_press_key",
        "phone_back",
    )

    private val LAUNCH_TOOLS = setOf(
        "phone_launch_app",
        "phone_open_link",
    )

    private val READ_TOOLS = setOf(
        "phone_observe",
        "phone_list_elements",
        "phone_query",
        "phone_extract",
        "phone_find_visually",
        "phone_describe",
    )

    /** The step [reason] names at or after [current], or null when it names none clearly. */
    fun advance(plan: List<String>, current: Int, reason: String?): Int? {
        val r = norm(reason ?: return null).takeIf { it.length >= 2 } ?: return null
        var best: Int? = null
        var bestScore = 0.0
        for (i in current.coerceAtLeast(0) until plan.size) {
            val s = norm(plan[i]).takeIf { it.length >= 2 } ?: continue
            val score = if (r.contains(s) || s.contains(r)) 1.0 else dice(r, s)
            if (score > bestScore) { bestScore = score; best = i }
        }
        return best?.takeIf { bestScore >= MIN_SCORE && it > current }
    }

    /**
     * Advances the plan cursor based on verified tool execution results rather than pre-execution intent.
     *
     * Rules:
     *  - Failed / refused / uncertain tool calls never tick any step.
     *  - Write tools whose observed effect is `no_effect` never tick any step.
     *  - Read tools never jump past uncompleted action steps: they advance at most one step and only when the
     *    actual screen text / app name corroborates the step.
     *  - Successful writes/launches advance at most one step at a time unless skipped steps are directly corroborated
     *    by the executed action text and observed screen text.
     */
    fun advanceVerified(plan: List<String>, current: Int, evidence: StepEvidence): Int? {
        if (plan.size <= 1) return null
        val cur = current.coerceIn(0, plan.lastIndex)
        if (cur >= plan.lastIndex) return null
        if (!evidence.succeeded) return null
        if (evidence.tool in WRITE_TOOLS && evidence.effectKind == "no_effect") return null

        val actionNorm = norm(evidence.actionText.orEmpty())
        val screenNorm = norm(evidence.screenText.orEmpty())

        // Launching the target app completes step 0 ("打开XX") and moves focus to step 1.
        if (evidence.tool in LAUNCH_TOOLS && cur == 0) {
            val step0 = norm(plan[0])
            val isOpenVerb = LAUNCH_STEP_VERBS.any { step0.contains(it) }
            if (isOpenVerb) {
                return 1
            }
        }

        // Pure read tools must never tick off unexecuted search/tap/compare steps just because the model repeated
        // the overall goal in `reason`. Only advance by 1 when real screen text corroborates the current/next step.
        if (evidence.tool in READ_TOOLS) {
            if (screenNorm.length < 2) return null
            val nextIdx = cur + 1
            val currentStepNorm = norm(plan[cur])
            val nextStepNorm = norm(plan[nextIdx])
            val screenCorroborates = overlapsMeaningfully(screenNorm, nextStepNorm) ||
                (overlapsMeaningfully(screenNorm, currentStepNorm) && advance(plan, cur, evidence.reason) == nextIdx)
            return if (screenCorroborates) nextIdx else null
        }

        // Verified write/launch tool with real effect:
        // 1) If the executed action text or resulting screen text clearly completes the *current* step, tick it and
        //    advance to `cur + 1`.
        val currentStepNorm = norm(plan[cur])
        val completedCurrent = overlapsMeaningfully(actionNorm, currentStepNorm) ||
            (actionNorm.length >= 2 && overlapsMeaningfully(screenNorm, currentStepNorm))
        if (completedCurrent) {
            return (cur + 1).takeIf { it < plan.size }
        }

        // 2) Otherwise check if the executed action/screen/reason clearly landed on a later step.
        val reasonCandidate = advance(plan, cur, evidence.reason)
        val actionCandidate = bestMatch(plan, cur, actionNorm, minScore = ACTION_MIN_SCORE)
        val screenCandidate = bestMatch(plan, cur, screenNorm, minScore = SCREEN_MIN_SCORE)

        val candidate = listOfNotNull(actionCandidate, reasonCandidate, screenCandidate).maxOrNull() ?: return null
        if (candidate <= cur) return null

        // Never jump multiple steps ahead on a single action unless intermediate steps are corroborated by real
        // executed action/screen text (prevents a single tap from ticking an entire plan on the home screen).
        val capped = if (candidate > cur + 1) {
            val intermediateCorroborated = (cur until candidate).all { idx ->
                val stepNorm = norm(plan[idx])
                overlapsMeaningfully(actionNorm, stepNorm) || overlapsMeaningfully(screenNorm, stepNorm)
            }
            if (intermediateCorroborated) candidate else cur + 1
        } else {
            candidate
        }
        return capped.takeIf { it > cur && it < plan.size }
    }

    private fun bestMatch(plan: List<String>, current: Int, textNorm: String, minScore: Double): Int? {
        if (textNorm.length < 2) return null
        var best: Int? = null
        var bestScore = 0.0
        for (i in current until plan.size) {
            val s = norm(plan[i]).takeIf { it.length >= 2 } ?: continue
            val score = if (textNorm.contains(s) || s.contains(textNorm)) 1.0 else dice(textNorm, s)
            if (score > bestScore) { bestScore = score; best = i }
        }
        return best?.takeIf { bestScore >= minScore && it > current }
    }

    private fun overlapsMeaningfully(haystackNorm: String, stepNorm: String): Boolean {
        if (haystackNorm.length < 2 || stepNorm.length < 2) return false
        if (haystackNorm.contains(stepNorm)) return true
        val stepGrams = bigrams(stepNorm).toSet()
        if (stepGrams.isEmpty()) return false
        val hits = stepGrams.count { it in haystackNorm }
        return hits >= 2 && hits.toDouble() / stepGrams.size >= 0.35
    }

    private fun norm(s: String): String = s.filter { it.isLetterOrDigit() }.lowercase()

    private fun bigrams(s: String): List<String> = if (s.length < 2) listOf(s) else s.windowed(2)

    private fun dice(a: String, b: String): Double {
        val x = bigrams(a)
        val y = bigrams(b).toMutableList()
        var hit = 0
        for (g in x) if (y.remove(g)) hit++
        return 2.0 * hit / (x.size + bigrams(b).size)
    }

    private const val MIN_SCORE = 0.5
    private const val ACTION_MIN_SCORE = 0.35
    private const val SCREEN_MIN_SCORE = 0.45
    private val LAUNCH_STEP_VERBS = listOf(
        "打开", // i18n-allow: matches planner step verb in Chinese plans, never user-facing copy
        "启动", // i18n-allow: matches planner step verb in Chinese plans, never user-facing copy
        "进入", // i18n-allow: matches planner step verb in Chinese plans, never user-facing copy
        "open",
        "launch",
    )
}
