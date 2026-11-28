/*
 * The account/role shapes follow wangzan101/Mika's `settings/ProviderStore.kt` (Apache-2.0, commit
 * 6408516c6639e474fbd9953be4c4bf7f0e21b763): a Provider with a cached model list, verified/typed model sets, a
 * three-case RoleChoice and a bounded fallback chain. Re-typed for this app's stores and naming — see NOTICE.
 *
 * One deliberate difference: Mika keeps an internal `ProviderConfig` layer (a per-model record with capabilities)
 * between an account and a role, created on selection and pruned when unused. Here a role names the pair
 * ([ModelRef]: account id + model name) directly, because that pair is the only thing this app's planner can use.
 * The three-case shape of [RoleChoice] is kept.
 */
package dev.pocketagent.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * One model the provider's own list reported, with the capability hints the list carried.
 *
 * Everything except [id] is optional: providers disclose different amounts, and a missing hint means "not said",
 * never "unsupported". The reasoning fields are kept as the vendor spells them (OpenRouter's
 * `supported_parameters`, Gemini's `thinking`) so the reasoning layer can read them without this class guessing.
 */
data class CachedModel(
    val id: String,
    /** What the provider calls it on screen, when that differs from [id]. */
    val displayName: String = "",
    /** The model's own context window in tokens, when the list says. */
    val contextWindow: Int? = null,
    /** Whether this model accepts an image, per the list. Null when the list does not say. */
    val vision: Boolean? = null,
    /** Whether this model can call tools, per the list. */
    val toolCalls: Boolean? = null,
    /** The reasoning levels this model documents (an OpenAI-compatible list rarely has them). */
    val reasoningEfforts: List<String>? = null,
    /** The thinking modes this model accepts (Gemini's `thinking`, OpenRouter's `supported_parameters`). */
    val thinkingTypes: List<String>? = null,
    /** Provider-specific capability words, lowercased, as the list reported them. */
    val capabilities: List<String> = emptyList(),
) {
    fun encode(): JSONObject = JSONObject().apply {
        put("id", id)
        if (displayName.isNotEmpty()) put("displayName", displayName)
        contextWindow?.let { put("contextWindow", it) }
        vision?.let { put("vision", it) }
        toolCalls?.let { put("toolCalls", it) }
        reasoningEfforts?.let { levels -> put("reasoningEfforts", JSONArray(levels)) }
        thinkingTypes?.let { types -> put("thinkingTypes", JSONArray(types)) }
        if (capabilities.isNotEmpty()) put("capabilities", JSONArray(capabilities))
    }

    companion object {
        fun decode(json: JSONObject): CachedModel? {
            val id = json.optString("id").takeIf { it.isNotEmpty() } ?: return null
            return CachedModel(
                id = id,
                displayName = json.optString("displayName"),
                contextWindow = json.optInt("contextWindow", 0).takeIf { it > 0 },
                vision = json.optBooleanOrNull("vision"),
                toolCalls = json.optBooleanOrNull("toolCalls"),
                reasoningEfforts = json.optStringList("reasoningEfforts"),
                thinkingTypes = json.optStringList("thinkingTypes"),
                capabilities = json.optStringList("capabilities").orEmpty(),
            )
        }
    }
}

/**
 * One connected service: where it is, which protocol it speaks, and what its own list last said.
 *
 * The key is **not** here. It lives encrypted in the secret store under `llm.profile.<id>`, so a structure that
 * gets copied into a page, a log line and a report cannot leak one. [keySlot] is the id, not the secret.
 *
 * [models] is null when the service has never been listed, and an empty list when it was listed and offered
 * nothing — a distinction the page must show, because "not fetched yet" and "this service lists nothing, type a
 * model yourself" are different instructions.
 */
data class ProviderAccount(
    /** Stable id; the key slot is derived from it, so renaming an account must not orphan its secret. */
    val id: String,
    /** Which catalogue entry this came from (`custom` for a fully owner-defined one). */
    val providerId: String,
    /** What the owner calls it. Free text a person typed, so it is not a translatable string. */
    val name: String,
    val flavor: ApiFlavor,
    val baseUrl: String,
    /** The provider's last known model list, or null when it was never fetched. */
    val models: List<CachedModel>? = null,
    /** When [models] was last fetched, epoch millis; null when never. A failed fetch does not move it. */
    val fetchedAtMs: Long? = null,
    /** Models this account answered with in a probe: for a service that lists nothing, this is the only proof. */
    val verifiedModels: Set<String> = emptySet(),
    /**
     * Models a **tool** probe proved can drive a task, distinct from [verifiedModels].
     *
     * A normal run's text answer proves the endpoint answers; it does not prove the model emits a call, which is
     * what every screen step needs. Keeping the two sets apart lets the page say which proof it has (review P1,
     * "a plain text answer must not set the same persistent tool-verified mark the probe sets").
     */
    val toolVerifiedModels: Set<String> = emptySet(),
    /** Models the owner typed themselves; a refresh must never drop them. */
    val typedModels: Set<String> = emptySet(),
    /**
     * The owner's own answer to "can this endpoint see a picture", or null to follow the catalogue.
     *
     * This is what makes a custom endpoint usable for vision: the catalogue cannot know, and probing with a real
     * screenshot to find out spends one before the feature decides it can run.
     */
    val visionDeclared: Boolean? = null,
    /** Whether opening the app/model page when the list is a day old should refresh it. */
    val autoRefreshDaily: Boolean = true,
    /** A header every request must carry (a conversation id), when the service demands one. */
    val sessionHeader: String? = null,
    /** True when the account was created without a successful probe or list — the page offers "test again". */
    val savedUntested: Boolean = false,
    /**
     * Models a role still uses that the newest list no longer offers.
     *
     * Kept rather than deleted: dropping one would silently leave that role pointing at nothing. They stay in the
     * picker, marked, so the owner can move the role before the entry disappears.
     */
    val staleModels: Set<String> = emptySet(),
    /**
     * Which generation of the credential slot this account's committed reference points at.
     *
     * 0 is the historical `llm.profile.<id>` slot. A key change is written into the next generation's slot and this
     * field is committed in the same `putAll` as the address, so a reader always holds a complete pair: the slot it
     * reads is the one the account it read points at (review P0-1b).
     */
    val credentialGeneration: Long = 0L,
    /**
     * Which dispatch configuration (address, protocol, credential) this row is on.
     *
     * Bumped by every save that can change where a request goes or what it is authorised with. A fetch or a
     * frozen binding carries the epoch it was resolved at, so a response or a credential read can tell "the pair
     * I was built from" from "the pair the store holds now" without the global version's unrelated writes
     * (a model-list cache, a verified mark) cancelling a run. Review P0-1 / P2.
     */
    val configEpoch: Long = 0L,
) {

    /** The secret-store slot for this account's key, selected by its committed [credentialGeneration]. */
    val keySlot: String get() = ProviderCatalog.keySlot(id, credentialGeneration)

    /** Whether a key is normally required: the catalogue says, with a local service's own answer winning. */
    val needsKey: Boolean get() = ProviderCatalog.needsKey(providerId)

    /** Whether this endpoint may be shown a picture. The owner's declaration wins over the catalogue's guess. */
    val seesImages: Boolean get() = visionDeclared ?: ProviderCatalog.declaresVision(providerId)

    /** The catalogue entry, for a logo, a category and a display name. */
    val entry: ProviderEntry? get() = ProviderCatalog.byId(providerId)

    /**
     * The provider id this account's wire format is resolved through.
     *
     * [ModelSettings.spec] resolves the adapter from a provider id, and a custom account has no catalogue address
     * of its own: its protocol is the owner's, so the id must be one the adapter table knows. Borrowing the
     * flavour's built-in id keeps that one meaning — "which wire format" — without a second table.
     */
    val wireId: String
        get() = if (providerId == ProviderCatalog.custom.id) {
            when (flavor) {
                ApiFlavor.OpenAi -> Providers.CUSTOM
                ApiFlavor.Anthropic -> Providers.ANTHROPIC
                ApiFlavor.Gemini -> Providers.GEMINI
            }
        } else {
            providerId
        }

    /** The settings one call to [model] on this account is made with. */
    fun settings(model: String, thinkingDepth: ThinkingDepth = ThinkingDepth.Deep): ModelSettings = ModelSettings(
        provider = wireId,
        baseUrl = baseUrl,
        model = model,
        thinkingDepth = thinkingDepth,
        vision = seesImages,
    )

    /** Every model name this account can be asked for: the list (if any), the verified ones, and the typed ones. */
    val knownModels: List<String>
        get() {
            val listed = models.orEmpty().map { it.id }
            return (listed + verifiedModels + typedModels).distinct()
        }

    /** The cached entry for [model], if the last list had it. */
    fun cached(model: String): CachedModel? = models?.firstOrNull { it.id == model }

    /**
     * A model that a role still uses but the newest list no longer offers.
     *
     * Such a model is kept (deleting it would silently break a role) and marked, so the page can say "no longer
     * offered" rather than "unknown".
     */
    fun missingFromList(model: String): Boolean = model in staleModels

    /** Whether [model] is one the owner typed themselves. */
    fun isTyped(model: String): Boolean = model in typedModels

    /** [models] plus the names that must survive a refresh: typed ones and ones a role still uses. */
    /**
     * This account with a freshly listed model set.
     *
     * What survives a refresh, and why each one is a rule:
     *
     *  - **a typed model** — the owner typed the name because the list did not have it;
     *  - **a model a role uses** ([keep]) — dropping it would silently break that role, so it stays and is marked
     *    ([staleModels]) instead of pretending to be current.
     *
     * A failed fetch never reaches here at all, so "the provider had a bad minute" cannot empty the picker.
     */
    fun withModels(listed: List<CachedModel>, atMs: Long, keep: Set<String> = emptySet()): ProviderAccount {
        val listedIds = listed.map { it.id }.toSet()
        val keptTyped = typedModels.filter { it !in listedIds }.map { id -> cached(id) ?: CachedModel(id) }
        val keptInUse = (keep - listedIds).map { id -> cached(id) ?: CachedModel(id) }
        return copy(
            models = listed + (keptTyped + keptInUse).distinctBy { it.id },
            //- only the ones still offered by nobody: a model the list now has is current again.
            staleModels = (keep - listedIds),
            fetchedAtMs = atMs,
            savedUntested = false,
        )
    }

    fun encode(): JSONObject = JSONObject().apply {
        put("id", id)
        put("providerId", providerId)
        put("name", name)
        put("flavor", flavor.name)
        put("baseUrl", baseUrl)
        put("autoRefresh", autoRefreshDaily)
        if (savedUntested) put("untested", true)
        visionDeclared?.let { put("vision", it) }
        sessionHeader?.let { put("sessionHeader", it) }
        fetchedAtMs?.let { put("fetchedAt", it) }
        if (staleModels.isNotEmpty()) put("staleModels", JSONArray(staleModels.toList().sorted()))
        if (verifiedModels.isNotEmpty()) put("verifiedModels", JSONArray(verifiedModels.toList().sorted()))
        if (toolVerifiedModels.isNotEmpty()) put("toolVerifiedModels", JSONArray(toolVerifiedModels.toList().sorted()))
        if (typedModels.isNotEmpty()) put("typedModels", JSONArray(typedModels.toList().sorted()))
        if (credentialGeneration > 0L) put("keyGeneration", credentialGeneration)
        if (configEpoch > 0L) put("configEpoch", configEpoch)
        models?.let { list -> put("models", JSONArray().also { array -> list.forEach { array.put(it.encode()) } }) }
    }

    companion object {
        fun decode(json: JSONObject): ProviderAccount? {
            val id = json.optString("id").takeIf { it.isNotEmpty() } ?: return null
            val providerId = json.optString("providerId").takeIf { it.isNotEmpty() }
                ?: return null
            val flavor = ApiFlavor.entries.firstOrNull { it.name == json.optString("flavor") } ?: ApiFlavor.OpenAi
            val models = json.optJSONArray("models")?.let { array ->
                (0 until array.length()).mapNotNull { array.optJSONObject(it)?.let(CachedModel::decode) }
            }
            return ProviderAccount(
                id = id,
                providerId = providerId,
                name = json.optString("name"),
                flavor = flavor,
                baseUrl = json.optString("baseUrl"),
                models = models,
                fetchedAtMs = json.optLong("fetchedAt", 0L).takeIf { it > 0L },
                verifiedModels = json.optStringList("verifiedModels")?.toSet().orEmpty(),
                toolVerifiedModels = json.optStringList("toolVerifiedModels")?.toSet().orEmpty(),
                typedModels = json.optStringList("typedModels")?.toSet().orEmpty(),
                visionDeclared = json.optBooleanOrNull("vision"),
                autoRefreshDaily = json.optBoolean("autoRefresh", true),
                sessionHeader = json.optString("sessionHeader").takeIf { it.isNotEmpty() },
                savedUntested = json.optBoolean("untested", false),
                staleModels = json.optStringList("staleModels")?.toSet().orEmpty(),
                credentialGeneration = json.optLong("keyGeneration", 0L),
                configEpoch = json.optLong("configEpoch", 0L),
            )
        }
    }
}

/** Which model one role uses: one account's one model. */
data class ModelRef(
    /** The [ProviderAccount] id. Two accounts of one vendor are two accounts, not one. */
    val accountId: String,
    /** The provider's own model id, exactly as its list spells it. */
    val modelId: String,
) {
    fun encode(): JSONArray = JSONArray().put(accountId).put(modelId)

    /** `providerId:model`, the form the settings tools speak. A model name may contain ':' and '/', an id may not. */
    fun wire(): String = "$accountId:$modelId"

    companion object {
        fun decode(array: JSONArray?): ModelRef? {
            if (array == null || array.length() != 2) return null
            val accountId = array.optString(0).takeIf { it.isNotEmpty() } ?: return null
            val modelId = array.optString(1).takeIf { it.isNotEmpty() } ?: return null
            return ModelRef(accountId, modelId)
        }

        /** Parses `providerId:model`; the first colon is the separator because a model name may carry one. */
        fun ofWire(value: String?): ModelRef? {
            val text = value.orEmpty().trim()
            val at = text.indexOf(':')
            if (at <= 0 || at == text.length - 1) return null
            val accountId = text.substring(0, at).trim()
            val modelId = text.substring(at + 1).trim()
            if (accountId.isEmpty() || modelId.isEmpty()) return null
            return ModelRef(accountId, modelId)
        }
    }
}

/**
 * What one role is set to. The three cases are Mika's, because they are the three answers an owner has:
 * "this model", "whatever the main model is", and "not used".
 */
sealed interface RoleChoice {
    /** Use [ref]. */
    data class Model(val ref: ModelRef) : RoleChoice

    /** Follow the main model, including any change to it. */
    data object SameAsMain : RoleChoice

    /** Not used. Only the vision role may decline to run. */
    data object Off : RoleChoice

    companion object {
        /** `off`, `main`, or `account:model`. */
        fun ofWire(value: String?): RoleChoice? = when (value.orEmpty().trim().lowercase()) {
            "off", "none" -> Off
            "main", "same" -> SameAsMain
            else -> ModelRef.ofWire(value)?.let { Model(it) }
        }
    }
}

/**
 * The two roles this app has, and the main model's bounded fallback chain.
 *
 * [main] is the account/model a plan is made with; null means nothing is chosen yet. [vision] defaults to off: a
 * screenshot costs a provider call, so it is never inferred from a capability flag. The chain holds at most
 * [MAX_FALLBACKS] entries, tried in order by [Failover] — that rule is not re-stated here.
 */
data class RoleChoices(
    val main: ModelRef? = null,
    val vision: RoleChoice = RoleChoice.Off,
    val mainFallbacks: List<ModelRef> = emptyList(),
) {

    /** The vision role's answer: the model it names, "whatever main is", or nothing. */
    fun visionRef(): ModelRef? = when (val choice = vision) {
        is RoleChoice.Model -> choice.ref
        RoleChoice.SameAsMain -> main
        RoleChoice.Off -> null
    }

    /** Whether the vision role uses [ref], directly or by following main. */
    fun usesVision(ref: ModelRef?): Boolean = ref != null && visionRef() == ref

    /**
     * This choice set with [ref] removed and any dangling references dropped.
     *
     * Called after an account or a model entry disappears: a role pointing at something that is gone must go back
     * to its default rather than make the planner build a client for nothing.
     */
    fun keepOnly(exists: (ModelRef) -> Boolean): RoleChoices = RoleChoices(
        main = main?.takeIf(exists),
        vision = when {
            main?.takeIf(exists) == null && (vision is RoleChoice.Model || vision == RoleChoice.SameAsMain) -> RoleChoice.Off
            vision is RoleChoice.Model && !exists((vision as RoleChoice.Model).ref) -> RoleChoice.Off
            else -> vision
        },
        mainFallbacks = mainFallbacks.filter { exists(it) },
    )

    /**
     * Adds or moves [ref] into a fallback slot; the chain keeps at most [MAX_FALLBACKS] and never holds main twice.
     *
     * Insertion follows Mika's rule, which is what makes the two-slot UI behave: a model already in the chain moves,
     * a free slot is filled in place, a full chain rejects the new entry.
     */
    fun withFallback(slot: Int, ref: ModelRef?): RoleChoices? {
        if (slot < 0 || slot >= MAX_FALLBACKS) return null
        val current = mainFallbacks
        val next = when {
            ref == null -> if (slot in current.indices) current.toMutableList().apply { removeAt(slot) } else return this
            ref == main -> return this
            ref in current -> {
                val rest = current.filter { it != ref }
                rest.toMutableList().apply { add(minOf(slot, rest.size), ref) }
            }
            slot in current.indices -> current.toMutableList().apply { this[slot] = ref }
            current.size < MAX_FALLBACKS -> current + ref
            else -> return null
        }
        if (next == current) return this
        return copy(mainFallbacks = next)
    }

    fun encode(): JSONObject = JSONObject().apply {
        main?.let { put("main", it.encode()) }
        when (val choice = vision) {
            is RoleChoice.Model -> put("vision", choice.ref.encode())
            RoleChoice.SameAsMain -> put("vision", "main")
            RoleChoice.Off -> put("vision", "off")
        }
        if (mainFallbacks.isNotEmpty()) {
            put("fallbacks", JSONArray().also { array -> mainFallbacks.forEach { array.put(it.encode()) } })
        }
    }

    companion object {
        /** Mika's limit, kept because the page's two slots are the whole of the UI. */
        const val MAX_FALLBACKS = 2

        fun decode(json: JSONObject?): RoleChoices {
            if (json == null) return RoleChoices()
            val main = ModelRef.decode(json.optJSONArray("main"))
            val vision = when (val raw = json.opt("vision")) {
                is JSONArray -> ModelRef.decode(raw)?.let { RoleChoice.Model(it) }
                is String -> RoleChoice.ofWire(raw)
                else -> null
            } ?: RoleChoice.Off
            val array = json.optJSONArray("fallbacks")
            val fallbacks = if (array == null) emptyList() else (0 until array.length())
                .mapNotNull { ModelRef.decode(array.optJSONArray(it)) }
                .distinct()
                .filter { it != main }
                .take(MAX_FALLBACKS)
            return RoleChoices(main = main, vision = vision, mainFallbacks = fallbacks)
        }
    }
}

/**
 * The state of one account's model list fetch, as the page shows it.
 *
 * [Failed] keeps [previousCount] so the page can say "refresh failed, N models from the last good list are still
 * available" — the list itself is never cleared by a failure.
 */
sealed interface ModelFetch {
    data object Idle : ModelFetch

    data object Loading : ModelFetch

    data class Ok(val atMs: Long, val count: Int) : ModelFetch

    data class Failed(
        val cause: ProbeFailure,
        /** How many models the last successful fetch left behind; 0 when there was none. */
        val previousCount: Int = 0,
    ) : ModelFetch
}

/**
 * What one "test connection" actually measured.
 *
 * The three fields are the receipt the review's P0 asks for: the page can say "connected — account B, model X", and a
 * reader can check that against what the run uses. Never a key, never a body.
 */
data class ModelProbeResult(
    val accountId: String,
    /** The model id the probe was sent with — not necessarily the one the caller typed, when it was resolved. */
    val modelId: String,
    /** The address it was sent to. Safe: an address is not a credential, and it is the fact being reported. */
    val baseUrl: String,
    /**
     * The configuration version the probe was aimed at.
     *
     * The page compares it with the store's: a result that comes back after the owner saved a different address or key
     * describes a setup that no longer exists, and must not be shown as "this one works" (review P1-5).
     */
    val configVersion: Long = 0L,
    /**
     * The account's own [ProviderAccount.configEpoch] when the probe was aimed at it.
     *
     * The page compares this with the account's current epoch: the global version is bumped by every account and by
     * unrelated writes, so only the per-account epoch can say "this result belongs to the pair that is stored now"
     * (review P1-5 / R2). Defaulted so an old caller keeps compiling; the controller always fills it.
     */
    val configEpoch: Long = 0L,
    /** The probe's own table, so the page's wording for "wrong key" and "no credit" is the existing one. */
    val result: dev.pocketagent.llm.probe.TestResult,
    /**
     * The three-way answer when a tool leg ran; null for a plain connectivity check.
     *
     * The page needs both: [result] keeps its existing wording for "wrong key", and [verdict] adds the case `result`
     * cannot express — "connected, but the model will not call tools" (review P1-4).
     */
    val verdict: ProbeVerdict? = null,
) {
    /** Whether the endpoint answered and can be used. */
    val ok: Boolean get() = result is dev.pocketagent.llm.probe.TestResult.Ok

    override fun toString(): String = "ModelProbeResult($accountId:$modelId ok=$ok ${result::class.simpleName})"
}

/**
 * What a "test connection" proved, as the three answers that lead to different next steps.
 *
 * A task's every step is a tool call, so an endpoint that answers beautifully and never emits one is **connected but
 * unusable** — which is neither "works" nor "the key is wrong" (review P1-4). Keeping that as a distinct case is what
 * stops the page from lighting green on a setup that fails on the first task.
 */
sealed interface ProbeVerdict {
    /** The endpoint answered and the model called the probe's own tool. */
    data class Works(val latencyMs: Long, val toolName: String) : ProbeVerdict

    /**
     * The key and the address are fine, and the model did not make a usable tool call.
     *
     * [detail] says which kind, because the owner's next step differs: a prose answer is "this model cannot drive a
     * task", a wrong call is "its tool format is not one a task can send".
     */
    data class ToolsFailed(val latencyMs: Long, val detail: ToolsFailure) : ProbeVerdict

    /** Nothing was proven: no answer, or an answer that is not a usable reply. */
    data class Fails(val result: dev.pocketagent.llm.probe.TestResult) : ProbeVerdict
}

/** Why a connected endpoint still cannot drive a task. */
enum class ToolsFailure {
    /** The model answered in prose instead of calling the tool. */
    NoToolCall,

    /** A call arrived, but not the probe's tool. */
    WrongTool,

    /** A call arrived with arguments that are not a JSON object. */
    MalformedArguments,
}

/** Why a probe failed, in the terms the page offers a next step for. Mirrors [dev.pocketagent.llm.probe.TestResult]. */
sealed interface ProbeFailure {
    /** 401/403, or a provider that reports a bad key as 400. */
    data object BadKey : ProbeFailure

    /** 404, or an address/model this provider does not offer. */
    data object NotFound : ProbeFailure

    data object RateLimited : ProbeFailure

    /** 402: the key works and the account has no credit. */
    data object NoCredit : ProbeFailure

    data object Network : ProbeFailure

    data object Timeout : ProbeFailure

    data object Tls : ProbeFailure

    /** A 2xx whose body was not the shape asked for, or an unusable address before any request. */
    data object Malformed : ProbeFailure

    /** Anything else, with the status code when there was one (0 = before the request). */
    data class Unexpected(val code: Int) : ProbeFailure

    /**
     * The answer described a configuration that has since changed, so it was discarded rather than published.
     *
     * Not an error the owner has to act on: the fetch was for an address or an account that is gone now, and the next
     * refresh (for whatever replaced it) is the real answer. Reported so a page can stop saying "loading".
     */
    data object Stale : ProbeFailure
}

// ------------------------------------------------------------------ JSON helpers

internal fun JSONObject.optBooleanOrNull(key: String): Boolean? =
    if (!has(key) || isNull(key)) null else optBoolean(key)

internal fun JSONObject.optStringList(key: String): List<String>? {
    val array = optJSONArray(key) ?: return null
    return (0 until array.length()).mapNotNull { array.optString(it).takeIf { it.isNotEmpty() } }
}
