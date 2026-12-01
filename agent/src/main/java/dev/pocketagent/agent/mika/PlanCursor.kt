package dev.pocketagent.agent.mika

/**
 * Which plan step a tool call is working on, read from the call's own `reason` (tt 11-30).
 *
 * The planner writes the steps (open Settings, tap the search box at the top, type Bluetooth) and the model names the
 * same step in each call's reason (tap the search box, type Bluetooth in English). Counting tool calls ticked steps that never happened; never
 * moving left the card on step 1 for a whole run. This moves forward only, and only on a clear match.
 */
internal object PlanCursor {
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
}
