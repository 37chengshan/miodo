/*
 * Ported from wangzan101/Mika, app/src/main/java/com/wangzan101/mika/settings/ReasoningOptions.kt and
 * .../ReasoningControl.kt (Apache-2.0, commit 6408516c6639e474fbd9953be4c4bf7f0e21b763), see NOTICE.
 *
 * What was taken: the priority order (model list → provider preset → generic), the "the provider did not declare
 * this" marker, and the rule that nothing is guessed where a wrong guess costs a rejected request.
 * What was rewritten: the type is ours; detection returns the source, the support state and when it was decided; and a
 * model's own manually entered levels and the selected level are per (account, model, role), which Mika keeps per role
 * only (`roles.reasoningEffort(role)`).
 */
package dev.pocketagent.model

/** The role a model is bound to. Each role's model takes its own thinking level (review §1 P0 item 2). */
enum class ReasoningRole {
    /** The model a task plans with. */
    Main,

    /** The model asked about a picture; off most of the time, and a different family may take different levels. */
    Vision,

    /** A standby model tried when the main one cannot answer. */
    Fallback;

    /** The role's lower-case name, used inside a store key. */
    val wire: String get() = name.lowercase()

    companion object {
        fun ofWire(value: String?): ReasoningRole? = entries.firstOrNull { it.wire == value?.trim()?.lowercase() }
    }
}

/**
 * Where a level set came from, in the order a person should trust it.
 *
 * [declared] answers the one question a settings page must not get wrong: may this row call itself "what the provider
 * says", or must it say "nobody declared this"?
 */
enum class ReasoningSource {
    /** The owner typed these levels for this model; they win over everything detected. */
    Manual,

    /** The provider's own model-list API said what this model accepts (`supported_parameters`, `capabilities.effort`). */
    Api,

    /** The provider preset carries the levels its documentation lists (DeepSeek: none/low/high/max). */
    Preset,

    /** Nothing declared anything; the model id was recognised as a thinking model by name (`r1`, `reasoner`, …). */
    Inferred,

    /** Nothing said anything, so the generic ladder is offered: the page must say so and the default is "send no field". */
    Generic;

    /** True when a provider actually declared these levels (not inferred, not the generic ladder). */
    val declared: Boolean get() = this == Manual || this == Api || this == Preset
}

/**
 * What is known about whether this model can think at all.
 *
 * Kept apart from [ReasoningSource] on purpose: "the API says this model cannot reason" and "nobody told us anything,
 * so here is the generic ladder" are different facts, and a page that renders them the same way tells the owner that
 * a guess is a decision. Each state has its own test.
 */
enum class ReasoningSupport {
    /** A provider (or the owner) said what this model takes. */
    Declared,

    /** The model id looks like a thinking model's, and its family's documented levels are offered. */
    Inferred,

    /** The model-list API said this model cannot reason: there is no ladder at all. */
    Unsupported,

    /** Nothing is known: the generic ladder is offered, and nothing is sent until the owner picks one. */
    Unknown,
}

/**
 * What a model-list API returned about one model, as far as thinking is concerned.
 *
 * Deliberately a plain data class and not the API's own JSON: the probe and SMC-M's provider store both produce one,
 * and this module must not learn two wire shapes. [of] is the one bridge from the store's [CachedModel], so a caller
 * that has a model list does not have to re-derive which field means what.
 */
data class ReasoningHints(
    /** The API listed reasoning support for this model (`supported_parameters: [reasoning]`, a `thinking` object). */
    val apiSupportsReasoning: Boolean? = null,
    /** The levels the API itself listed, in its own order, verbatim (may hold names this build does not know). */
    val declaredEfforts: List<String>? = null,
    /** A per-request thinking budget (Gemini's `thinkingBudget`), when the API documented one for this model. */
    val budgetRange: IntRange? = null,
    /** The API said this model cannot reason at all, which is a declaration and outranks inference. */
    val apiRefusesReasoning: Boolean = false,
) {
    companion object {
        /**
         * The hints [model]'s list entry carries, or null when the entry does not exist.
         *
         * One bridge rather than each caller reading [CachedModel]'s two fields itself: `reasoningEfforts` is a vendor
         * vocabulary (DeepSeek's `low/high/max`, OpenRouter's `supported_parameters`) and `thinkingTypes` is a list of
         * *modes* (`enabled`, `disabled`, `adaptive`), not of levels — folding the second into [declaredEfforts] would
         * offer "adaptive" as a level a request can carry.
         */
        fun of(model: CachedModel?): ReasoningHints? {
            if (model == null) return null
            val declared = model.reasoningEfforts?.takeIf { it.isNotEmpty() }
            // A list that names no levels but says this model cannot think is a declaration too: the store answers
            // "no" explicitly for such models, and that answer must outrank the model-name inference.
            val refuses = declared == null && model.thinkingTypes?.isEmpty() == true
            if (declared == null && !refuses) return null
            return ReasoningHints(
                apiSupportsReasoning = declared != null || model.thinkingTypes != null,
                declaredEfforts = declared,
                apiRefusesReasoning = refuses,
            )
        }
    }
}

/**
 * The levels one (provider, model) pair accepts, where that answer came from, and what is known about support.
 *
 * [levels] is a list of [wire] strings — the exact text a request carries (`high`, `none`) or a numeric protocol's
 * budget in `budget:<n>` form. It is empty only for [ReasoningSupport.Unsupported]: a protocol with no ladder at all.
 */
data class ReasoningOptions(
    val levels: List<String>,
    val source: ReasoningSource,
    val support: ReasoningSupport,
    /** When this was decided, epoch millis; a refreshed model list re-detects and moves it. */
    val detectedAt: Long,
    /** A short, non-localised detail for the evidence file (the API's list, the id that was recognised). */
    val detail: String? = null,
) {
    /** True when a page must draw a ladder; empty means "this model cannot think", not "no data". */
    val selectable: Boolean get() = levels.isNotEmpty()

    /** The default to select: `none` when a protocol can switch thinking off, else the first level. */
    val defaultWire: String? get() = levels.firstOrNull { it == OFF } ?: levels.firstOrNull()

    companion object {
        const val OFF = "none"

        /** No ladder at all: the model-list API said this model cannot reason. */
        fun unsupported(now: Long, detail: String? = null) =
            ReasoningOptions(emptyList(), ReasoningSource.Api, ReasoningSupport.Unsupported, now, detail)
    }
}

/**
 * One protocol's thinking field, as the client writes it.
 *
 * The three flavours of this app's wire family spell "think harder" three different ways, and a level that means "off"
 * one way means nothing three ways later. This enum is the single translation table; [ReasoningWire] holds the values.
 */
enum class ReasoningProtocol {
    /** `reasoning_effort: "high"` — a string. */
    OpenAiEffort,

    /** `thinking.budget_tokens: 4096` / `output_config.effort` — a number of tokens, or a named tier. */
    AnthropicBudget,

    /** `generationConfig.thinkingConfig.thinkingBudget: 4096` — a number of tokens. */
    GeminiBudget;

    companion object {
        fun of(flavor: ApiFlavor): ReasoningProtocol = when (flavor) {
            ApiFlavor.OpenAi -> OpenAiEffort
            ApiFlavor.Anthropic -> AnthropicBudget
            ApiFlavor.Gemini -> GeminiBudget
        }
    }
}

/**
 * The reasoning catalogue: which levels each (provider, model) accepts, and what a level means per protocol.
 *
 * Five places can answer, tried in this order, each reporting the one it used:
 *
 *  1. the owner's own levels for this model ([ReasoningStore]) — [ReasoningSource.Manual];
 *  2. the model-list API's own answer ([ReasoningHints.declaredEfforts]) — [ReasoningSource.Api];
 *  3. the provider preset's documented levels ([PRESETS]) — [ReasoningSource.Preset];
 *  4. the model id's shape ([INFERRED_IDS]) — [ReasoningSource.Inferred];
 *  5. nothing: the generic ladder — [ReasoningSource.Generic], [ReasoningSupport.Unknown].
 *
 * Mika's own table (`ReasoningOptions.of`) is the source of steps 2–5, including why step 5 exists: "对不上预设的
 * OpenAI 兼容地址(第三方网关)也照给通用档位并标「来源不是服务商」,让入口能渲染、由用户显式承担风险". This file keeps
 * that, and drops Mika's OpenAI-subscription special case (`ultra`, which its own server rejected) since this app has
 * no such provider.
 */
object ReasoningCatalog {

    /**
     * The generic ladder offered when nobody declared anything.
     *
     * `none` first: a level the owner did not ask for must never turn thinking on by itself, and the settings page
     * defaults to sending no field at all, which is the provider's own default.
     */
    val GENERIC: List<String> = listOf("none", "minimal", "low", "medium", "high", "xhigh", "max")

    /**
     * Levels each built-in provider's documentation lists, and nothing else.
     *
     * DeepSeek's `create-chat-completion` documents `none/low/high/max` for `reasoning_effort`, and that `minimal`,
     * `medium` and `xhigh` are aliases it may accept but does not list — offering them would be guessing. Every other
     * provider in this app's table documents no level at all, which is an honest empty list: its models get the
     * generic ladder marked as unknown.
     *
     * Keyed by provider id so one entry covers every account of a vendor; the table itself is
     * [ProviderCatalog]'s, because a provider that exists in the picker must have a wire format and the reverse.
     */
    fun declaredLevels(providerId: String): List<String> = when (ProviderCatalog.byId(providerId)?.id ?: providerId) {
        Providers.DEEPSEEK -> listOf("none", "low", "high", "max")
        else -> emptyList()
    }

    /** Model ids that are a thinking model by construction, and the levels their family documents. */
    /**
     * The documented thinking ladder of a model id's **family**, or null when the id names no family this build knows.
     *
     * A table, not a chain of `if`s, because the two halves of each row are the whole answer and a reader has to be able
     * to check one against the vendor's documentation: the regex says which ids belong to the family, the ladder says
     * what that family documents.
     *
     * Deliberately keyed by **model id only, never by provider.** A gateway (Open Design, OpenRouter, a company proxy)
     * serves the same models under its own provider id, and the old table's provider-keyed answer left
     * `deepseek-v4.1-flash-eco` on a custom endpoint at `Generic` — the exact case the settings page then showed as
     * "nobody declared this" for a model whose family documents its ladder. The reverse risk (a proxy renaming a
     * non-thinking model `deepseek-chat`) is why the result is reported as [ReasoningSupport.Inferred] and never as a
     * provider declaration: a guess is labelled a guess.
     *
     * Order matters only where two families could match; the first match wins.
     */
    private val FAMILIES: List<ModelFamily> = listOf(
        // ---- DeepSeek: every id of the family, versioned and suffixed alike (deepseek-chat, deepseek-v4.1-flash-eco,
        // deepseek-reasoner). The reasoner cannot switch thinking off; the chat ids document the effort ladder only,
        // which is why the table gives the documented words rather than an on/off pair.
        ModelFamily(
            name = "deepseek",
            pattern = Regex("""(?:^|/)deepseek[-@]""", RegexOption.IGNORE_CASE),
            levels = listOf("none", "low", "high", "max"),
            // The reasoner family always thinks and never takes `none`; a filter rather than a second row, so the two
            // cannot drift apart as the ladder changes.
            refuseOff = Regex("""deepseek-reasoner""", RegexOption.IGNORE_CASE),
        ),
        // ---- Anthropic: extended thinking is a budget, and every modern Claude documents it.
        ModelFamily(
            name = "claude",
            pattern = Regex("""(?:^|/)claude""", RegexOption.IGNORE_CASE),
            levels = listOf("none", "low", "high"),
        ),
        // ---- OpenAI's reasoning families. `gpt-5…` and the o-series take low/medium/high; a plain `gpt-4o` does not
        // think at all and must not match, which is why the pattern names each family rather than a prefix.
        ModelFamily(
            name = "gpt-5",
            pattern = Regex("""(?:^|/)gpt-5""", RegexOption.IGNORE_CASE),
            levels = listOf("low", "medium", "high"),
        ),
        ModelFamily(
            name = "o-series",
            pattern = Regex("""(?:^|/)(?:o1|o3|o4)(?:-|$)""", RegexOption.IGNORE_CASE),
            levels = listOf("low", "medium", "high"),
        ),
        // ---- Gemini: 2.5 and 3.x both take a per-request budget; flash can switch it off, pro cannot.
        ModelFamily(
            name = "gemini-flash",
            pattern = Regex("""(?:^|/)gemini-(?:2\.5|2-5|3)[^/]*flash""", RegexOption.IGNORE_CASE),
            levels = listOf("none", "low", "high"),
        ),
        ModelFamily(
            name = "gemini-pro",
            pattern = Regex("""(?:^|/)gemini-(?:2\.5|2-5|3)""", RegexOption.IGNORE_CASE),
            levels = listOf("low", "high"),
        ),
        // ---- Qwen / 通义: the thinking models take a switch, so their ladder is the two ends of it.
        ModelFamily(
            name = "qwen",
            pattern = Regex("""(?:^|/)(?:qwq|qwen)""", RegexOption.IGNORE_CASE),
            levels = listOf("none", "high"),
            // Only the thinking products of the family: `qwen-max-latest` and the embedding ids are not thinking
            // models, and a ladder on them would offer a field their requests reject.
            require = Regex("""(?:qwen3|qwq|thinking)""", RegexOption.IGNORE_CASE),
        ),
        // ---- 智谱 GLM: 4.5 and up document a thinking switch.
        ModelFamily(
            name = "glm",
            pattern = Regex("""(?:^|/)glm""", RegexOption.IGNORE_CASE),
            levels = listOf("none", "high"),
            require = Regex("""(?:glm-4\.[5-9]|glm-5|glm-z)""", RegexOption.IGNORE_CASE),
        ),
        // ---- Kimi / Moonshot: the k-series reasoning models document it; the moonshot-v1 chat ids do not.
        ModelFamily(
            name = "kimi",
            pattern = Regex("""(?:^|/)(?:kimi|moonshot)""", RegexOption.IGNORE_CASE),
            levels = listOf("none", "high"),
            require = Regex("""(?:kimi-k|kimi-thinking|reasoner)""", RegexOption.IGNORE_CASE),
        ),
    )

    /** One row of [FAMILIES]: which ids, which documented ladder, and the two optional refinements. */
    private class ModelFamily(
        val name: String,
        /** The ids that belong to the family. */
        val pattern: Regex,
        /** The documented ladder, in the vendor's own words. */
        val levels: List<String>,
        /** When set, an id must ALSO match this to be a thinking model of the family (an embedding id is not). */
        val require: Regex? = null,
        /** When set, an id matching this cannot switch thinking off: its ladder drops the "off" level. */
        val refuseOff: Regex? = null,
    ) {
        fun ladderFor(model: String): List<String>? {
            if (!pattern.containsMatchIn(model)) return null
            if (require != null && !require.containsMatchIn(model)) return null
            return if (refuseOff?.containsMatchIn(model) == true) levels.filterNot { it == ReasoningOptions.OFF } else levels
        }
    }

    /** Number ranges a budget protocol accepts per family; the last match wins. */
    private val BUDGETS: List<Pair<Regex, IntRange>> = listOf(
        // Anthropic: 1024 is the documented floor for extended thinking, 32k the ceiling on current models.
        Regex("""claude""", RegexOption.IGNORE_CASE) to 1024..32_000,
        // Gemini 2.5/3.x: flash can be 0, pro 128; both cap at 24576 for one request.
        Regex("""gemini-2\.5-flash""", RegexOption.IGNORE_CASE) to 0..24_576,
        Regex("""gemini-2\.5-pro""", RegexOption.IGNORE_CASE) to 128..24_576,
        Regex("""gemini-3""", RegexOption.IGNORE_CASE) to 0..32_000,
    )

    /** The widest budget either protocol accepts, for a model nobody documented. */
    val GENERIC_BUDGET: IntRange = 0..32_000

    /**
     * The levels [model] should offer under [provider], and where that answer came from.
     *
     * [hints] is the model-list API's answer for this model, or null when the list has never been fetched or said
     * nothing. [manual] is the owner's own list for this (account, provider, model), which always wins.
     */
    fun detect(
        provider: String,
        model: String,
        hints: ReasoningHints? = null,
        manual: List<String>? = null,
        now: Long = System.currentTimeMillis(),
    ): ReasoningOptions {
        val protocol = ReasoningProtocol.of(Providers.spec(provider).flavor)
        val trimmedModel = model.trim()

        // 1 — the owner's own ladder, which outlives every detection.
        val manualLevels = manual?.let { canonicalLevels(it, protocol) }.orEmpty()
        if (manualLevels.isNotEmpty()) {
            return ReasoningOptions(
                manualLevels, ReasoningSource.Manual, ReasoningSupport.Declared, now, "owner",
            )
        }

        // 2 — a model list that says something, including "this model cannot reason".
        if (hints?.apiRefusesReasoning == true) return ReasoningOptions.unsupported(now, "api refused")
        val declared = hints?.declaredEfforts?.let { canonicalLevels(it, protocol) }?.takeIf { it.isNotEmpty() }
        if (declared != null) {
            return ReasoningOptions(declared, ReasoningSource.Api, ReasoningSupport.Declared, now, "model list")
        }

        // 3 — the provider preset's documented ladder.
        val preset = declaredLevels(Providers.spec(provider).id).takeIf { it.isNotEmpty() }
        if (preset != null) {
            return ReasoningOptions(preset, ReasoningSource.Preset, ReasoningSupport.Declared, now, provider)
        }

        // 4 — the model id's own family.
        val inferred = inferById(trimmedModel)
        if (inferred != null) {
            return ReasoningOptions(inferred, ReasoningSource.Inferred, ReasoningSupport.Inferred, now, trimmedModel)
        }

        // 5 — nothing is known. The generic ladder is offered for the page to render, and the default sends no field.
        return ReasoningOptions(GENERIC, ReasoningSource.Generic, ReasoningSupport.Unknown, now, protocol.name)
    }

    /** [detect] for a form that has not fetched a model list: preset, then inference, then generic. */
    fun detect(provider: String, model: String, now: Long = System.currentTimeMillis()): ReasoningOptions =
        detect(provider, model, hints = null, manual = null, now = now)

    /**
     * The levels a model id's own family documents, or null when the id is unrecognised.
     *
     * A name is a weak signal — a proxy can rename anything — which is exactly why [ReasoningSource.Inferred] is
     * reported rather than folded into "the provider said so".
     */
    fun inferById(model: String): List<String>? =
        FAMILIES.firstNotNullOfOrNull { it.ladderFor(model) }

    /** The family a model id belongs to, for a page that wants to say which one it recognised. */
    fun familyOf(model: String): String? =
        FAMILIES.firstOrNull { it.ladderFor(model) != null }?.name

    /** The budget range [model] accepts under [provider], from the API, the family, or the widest either accepts. */
    fun budgetRange(model: String, hints: ReasoningHints? = null): IntRange =
        hints?.budgetRange
            ?: BUDGETS.lastOrNull { (pattern, _) -> pattern.containsMatchIn(model) }?.second
            ?: GENERIC_BUDGET

    /**
     * One level in the form a store keeps and a request carries, or null when it is not a level at all.
     *
     * A text protocol's level is its own lower-case name; a numeric protocol's level is `budget:<n>` (or `none`).
     */
    fun normalize(protocol: ReasoningProtocol, level: String): String? {
        val clean = level.trim().lowercase()
        if (clean.isEmpty()) return null
        return when (protocol) {
            ReasoningProtocol.OpenAiEffort -> clean.takeIf { it in GENERIC }
            ReasoningProtocol.AnthropicBudget, ReasoningProtocol.GeminiBudget ->
                if (clean == ReasoningOptions.OFF) clean else budgetOf(clean)?.let { budgetWire(it) }
        }
    }

    fun normalize(provider: String, level: String): String? =
        normalize(ReasoningProtocol.of(Providers.spec(provider).flavor), level)

    /** The number in a `budget:4096` value, or in a bare `4096`; null for anything else. */
    fun budgetOf(level: String): Int? {
        val n = level.removePrefix("budget:").trim().toIntOrNull() ?: return null
        return n.takeIf { it >= 0 }
    }

    /** `budget:<n>`: the one spelling a page and a store share for a numeric protocol. */
    fun budgetWire(tokens: Int): String = "budget:${tokens.coerceAtLeast(0)}"

    /**
     * [levels] as the values a store keeps: trimmed, lower-cased, de-duplicated in the order given, and with a
     * number already in `budget:` form; a level this protocol cannot carry is dropped.
     *
     * This is the normalisation every writer shares, so the settings page, the planner's `settings` object and a
     * hand-edited file cannot disagree about what "the same list" means. Dropping is for *reading*: a write validates
     * first ([ReasoningLadder.validate]) and refuses rather than storing a shorter list than it was given.
     */
    fun canonicalLevels(levels: List<String>, protocol: ReasoningProtocol = ReasoningProtocol.OpenAiEffort): List<String> {
        val out = LinkedHashSet<String>()
        for (raw in levels) normalize(protocol, raw)?.let { out += it }
        return out.toList()
    }

    /** Sort [levels] into the catalogue's order; an unknown name keeps its place after the known ones. */
    fun sort(levels: List<String>, protocol: ReasoningProtocol = ReasoningProtocol.OpenAiEffort): List<String> {
        if (protocol != ReasoningProtocol.OpenAiEffort && levels.all { it == ReasoningOptions.OFF || it.startsWith("budget:") }) {
            // A budget ladder's order is arithmetic, not a name's rank — except "off", which is not a budget at all
            // and always comes first: a page that puts it between two numbers reads as a third number.
            return levels.sortedWith(
                compareBy<String> { if (it == ReasoningOptions.OFF) Int.MIN_VALUE else 0 }
                    .thenBy { it.removePrefix("budget:").toIntOrNull() ?: Int.MAX_VALUE },
            )
        }
        return levels.sortedBy { GENERIC.indexOf(it).takeIf { i -> i >= 0 } ?: GENERIC.size }
    }
}

/** Why a ladder the owner typed cannot be stored as it arrived; the settings page turns each into one sentence. */
enum class ReasoningProblem {
    /** A level that normalises to nothing (`""`, `" "`). */
    EmptyLevel,

    /** The same level twice (after normalisation). */
    DuplicateLevel,

    /** A text level this app does not know (`"ultra"`), or a number where a text protocol wants a word. */
    UnknownLevel,

    /** A budget outside [ReasoningCatalog.budgetRange] for this model. */
    BudgetOutOfRange,

    /** The ladder is longer than [ReasoningLadder.MAX_LEVELS]. */
    TooManyLevels,
}

/**
 * Validation for a ladder, shared by every writer so the settings page and the planner's `settings` object cannot
 * disagree about what a storable ladder is.
 *
 * The three cases review §1 P0 names are all here: **关** (`none`, kept as itself), **恢复自动** (an empty list, which
 * removes the ladder) and **值越界** ([BudgetOutOfRange] and [TooManyLevels]). A duplicate is refused rather than
 * folded: two chips reading `high` with one selected is a state nobody asked for, and silently keeping one would let
 * the page draw a row the store does not have.
 */
object ReasoningLadder {

    /** Refuse a ladder longer than this; an effort ladder is a handful of words, a budget one a handful of numbers. */
    const val MAX_LEVELS = 12

    /**
     * The validated ladder, or [Rejection] saying which rule it broke.
     *
     * A sealed result rather than [Result]: the failure is checked by callers that must answer the owner in one
     * sentence, and `Result`'s failure accessors are not part of the stdlib's public API surface.
     */
    sealed interface Checked {
        data class Ok(val levels: List<String>) : Checked

        data class Refused(val problem: ReasoningProblem) : Checked
    }

    /**
     * [levels] as they may be stored for [model], or the reason they may not.
     *
     * The returned list is [ReasoningCatalog.canonicalLevels] of the input in catalogue order: trimmed, lower-cased,
     * budgets in `budget:<n>` form, and the `none` level kept as itself (it is how a protocol switches thinking off).
     */
    fun validate(
        provider: String,
        model: String,
        levels: List<String>,
        hints: ReasoningHints? = null,
    ): Checked {
        // An effort protocol carries no number, so the one level must be a word; a budget protocol's must be a number.
        // `none` is the one level every protocol carries, and validateSingle handles it before this.
        val protocol = ReasoningProtocol.of(Providers.spec(provider).flavor)
        if (levels.size > MAX_LEVELS) return Checked.Refused(ReasoningProblem.TooManyLevels)
        if (levels.any { it.trim().isEmpty() }) return Checked.Refused(ReasoningProblem.EmptyLevel)

        val trimmed = levels.map { it.trim() }
        if (trimmed.map { it.lowercase() }.distinct().size != trimmed.size) {
            return Checked.Refused(ReasoningProblem.DuplicateLevel)
        }
        // A level this protocol cannot carry is refused rather than dropped: a page that shows what it stored must
        // store what it showed.
        if (trimmed.any { ReasoningCatalog.normalize(protocol, it) == null }) {
            return Checked.Refused(ReasoningProblem.UnknownLevel)
        }

        val canonical = ReasoningCatalog.canonicalLevels(trimmed, protocol)
        if (protocol != ReasoningProtocol.OpenAiEffort) {
            val range = ReasoningCatalog.budgetRange(model, hints)
            for (level in canonical) {
                if (level == ReasoningOptions.OFF) continue
                val tokens = ReasoningCatalog.budgetOf(level) ?: return Checked.Refused(ReasoningProblem.UnknownLevel)
                if (tokens !in range) return Checked.Refused(ReasoningProblem.BudgetOutOfRange)
            }
        }
        return Checked.Ok(ReasoningCatalog.sort(canonical, protocol))
    }
}
