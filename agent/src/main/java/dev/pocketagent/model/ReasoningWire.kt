/*
 * Ported from wangzan101/Mika, app/src/main/java/com/wangzan101/mika/settings/ReasoningOptions.kt,
 * core/src/main/kotlin/com/wangzan101/mika/core/model/AnthropicModel.kt and .../GeminiModel.kt
 * (Apache-2.0, commit 6408516c6639e474fbd9953be4c4bf7f0e21b763). See NOTICE.
 *
 * What was taken: how each of the three protocols spells a thinking level.
 *   - OpenAI-compatible: `reasoning_effort: "<level>"` — a string, omitted when the owner picked none;
 *   - Anthropic: `thinking: {type: "adaptive", display: "summarized"}` + `output_config: {effort: "<level>"}`, or
 *     `thinking: {type: "disabled"}` for off, with the completion cap raised while thinking is on;
 *   - Gemini: `generationConfig.thinkingConfig.thinkingBudget: <tokens>` (0 = off).
 * What was rewritten: the choice is a single selected level for the model in force (Mika has a level per role), the
 * ladder may be the owner's own numeric budgets, and Anthropic's budget form is ours because this app's adapter
 * sends one plain message and needs `budget_tokens` rather than a subscription tier's `adaptive` shortcut.
 */
package dev.pocketagent.model

/**
 * How a thinking level becomes a request body, per protocol.
 *
 * One translation table, consulted by every client, so the settings page's preview, the probe and a real plan cannot
 * disagree about what "high" means. A level this protocol does not take yields null and the field is omitted: sending
 * a guess is how a whole task starts failing with a 400.
 *
 * This object does not build a request; it answers "what would this level put on the wire", and the clients put that
 * where their own protocol wants it.
 */
object ReasoningWire {

    /** The value OpenAI-compatible providers receive as `reasoning_effort`, or null when no field is sent. */
    fun openAiEffort(level: String?): String? = level
        ?.trim()
        ?.lowercase()
        ?.takeIf { it.isNotEmpty() && it != ReasoningOptions.OFF && it in ReasoningCatalog.GENERIC }

    /**
     * Anthropic's two fields for one level, or null when the field is omitted.
     *
     * [off] is the explicit "do not think" (`thinking.type = disabled`); [effort] is `output_config.effort` for a
     * named level; [budgetTokens] is the numeric form the owner may have typed instead. Exactly one is set.
     */
    data class AnthropicThinking(val off: Boolean = false, val effort: String? = null, val budgetTokens: Int? = null)

    fun anthropicThinking(level: String?): AnthropicThinking? {
        val clean = level?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        if (clean == ReasoningOptions.OFF) return AnthropicThinking(off = true)
        ReasoningCatalog.budgetOf(clean)?.let { return AnthropicThinking(budgetTokens = it) }
        return if (clean in ReasoningCatalog.GENERIC) AnthropicThinking(effort = clean) else null
    }

    /** Gemini's `thinkingConfig.thinkingBudget`, or null when the field is omitted. */
    fun geminiBudget(level: String?): Int? {
        val clean = level?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        if (clean == ReasoningOptions.OFF) return 0
        ReasoningCatalog.budgetOf(clean)?.let { return it }
        // A named level on a budget protocol: the documented step per level, so a chip the page offered still
        // produces a number rather than being silently dropped.
        return when (clean) {
            "minimal" -> 512
            "low" -> 1_024
            "medium" -> 4_096
            "high" -> 8_192
            "xhigh" -> 16_384
            "max" -> 24_576
            else -> null
        }
    }

    /**
     * The level's wire form for the protocol [flavor] speaks, or null when the owner's choice cannot be sent.
     *
     * A budget protocol whose store holds a named level (the page switched flavour under the owner) still answers
     * with a number, because [geminiBudget] documents a step per name and Anthropic's effort form accepts the name.
     */
    fun wireFor(flavor: ApiFlavor, level: String?): String? {
        val clean = level?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return when (flavor) {
            ApiFlavor.OpenAi -> openAiEffort(clean)
            ApiFlavor.Anthropic -> clean.lowercase().takeIf {
                it == ReasoningOptions.OFF || it.startsWith("budget:") || it in ReasoningCatalog.GENERIC
            }
            ApiFlavor.Gemini -> geminiBudget(clean)?.toString()
        }
    }
}
