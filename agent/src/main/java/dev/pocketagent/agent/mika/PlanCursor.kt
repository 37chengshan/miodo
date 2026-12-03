package dev.pocketagent.agent.mika

/** Evidence for advancing one checklist item. A tool's explanation is not evidence. */
internal data class StepEvidence(
    val tool: String,
    val succeeded: Boolean,
    val effectKind: String? = null,
    val actionText: String? = null,
    val screenText: String? = null,
    val expectedPackage: String? = null,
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

    private val READ_TOOLS = setOf(
        "phone_observe",
        "phone_list_elements",
        "phone_query",
        "phone_extract",
        "phone_find_visually",
        "phone_describe",
    )

    fun advanceVerified(plan: List<String>, current: Int, evidence: StepEvidence): Int? {
        if (plan.size <= 1 || current !in plan.indices || !evidence.succeeded) return null
        val step = norm(plan[current])
        if (evidence.tool == "phone_launch_app" && current == 0 &&
            !evidence.expectedPackage.isNullOrBlank() &&
            evidence.actionText == evidence.expectedPackage &&
            LAUNCH_STEP_VERBS.any { step.startsWith(it) }
        ) {
            return 1
        }
        val observed = evidence.screenText.orEmpty()
        val actedOn = evidence.actionText.orEmpty()
        val corroborated = when (evidence.tool) {
            in READ_TOOLS -> READ_STEP_VERBS.any { step.startsWith(it) } &&
                matchesIdentifiers(plan[current], observed) && overlapsMeaningfully(norm(observed), step)
            in WRITE_TOOLS -> evidence.effectKind in setOf("done", "place_changed") &&
                matchesIdentifiers(plan[current], "$actedOn $observed") &&
                (overlapsMeaningfully(norm(actedOn), step) ||
                    (actedOn.isNotBlank() && overlapsMeaningfully(norm(observed), step)))
            else -> false
        }
        return (current + 1).takeIf { corroborated }
    }

    private val IDENTIFIER = Regex("""(?<![a-z0-9])[a-z]+[0-9]+(?![a-z0-9])""", RegexOption.IGNORE_CASE)

    /** For example, an M4 result cannot corroborate an M6 step. */
    private fun matchesIdentifiers(step: String, evidence: String): Boolean {
        val expected = IDENTIFIER.findAll(step).map { it.value.lowercase() }.toSet()
        if (expected.isEmpty()) return true
        val observed = IDENTIFIER.findAll(evidence).map { it.value.lowercase() }.toSet()
        return observed.containsAll(expected)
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

    private val READ_STEP_VERBS = listOf(
        "查看", "读取", "核对", "read", "check", "inspect", // i18n-allow: matches step verbs only
    )
    private val LAUNCH_STEP_VERBS = listOf(
        "打开", // i18n-allow: matches planner step verb in Chinese plans, never user-facing copy
        "启动", // i18n-allow: matches planner step verb in Chinese plans, never user-facing copy
        "进入", // i18n-allow: matches planner step verb in Chinese plans, never user-facing copy
        "open",
        "launch",
    )
}
