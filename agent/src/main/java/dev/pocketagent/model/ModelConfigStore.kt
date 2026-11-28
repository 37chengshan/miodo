package dev.pocketagent.model

import dev.pocketagent.secrets.KeyValueStore

/** What the settings page owns: which provider, which base URL, which model. The key is separate. */
data class ModelSettings(
    val provider: String,
    val baseUrl: String,
    val model: String,
    /**
     * True when an address is stored but unusable. The settings page must ask the user to fix it;
     * the planner refuses to send anything, because falling back to the provider default would
     * carry this configuration's key to a host the user did not choose.
     */
    val invalid: Boolean = false,
    /**
     * The three-way shortcut the composer's + menu has had since THINK; kept so that menu keeps working, and used as
     * the fallback when the owner has not picked a per-model level.
     */
    val thinkingDepth: ThinkingDepth = ThinkingDepth.Deep,
    /**
     * Whether this endpoint may be shown a picture, when the owner's account declared it.
     *
     * Null means "ask the catalogue" ([ProviderCatalog.declaresVision]) — which is what a legacy setting and any
     * account created before the declaration existed get. It is carried on the settings because a *client* is built
     * from this object, and the planner must not have to reach back into a store to learn one flag.
     */
    val vision: Boolean? = null,
    /**
     * The level the owner picked for this (account, model, role), in [ReasoningCatalog.normalize] form (`high`,
     * `none`, `budget:8192`), or null when they have not picked one and the provider's own default applies.
     *
     * A value here always wins over [thinkingDepth]: it is the explicit choice the model page shows selected, and the
     * shortcut must not silently override a chip the owner pressed. This is the **main** role's level; a vision or
     * fallback call asks [ModelConfigStore.reasoningLevel] for its own, because each role's model may differ.
     */
    val reasoningLevel: String? = null,
) {
    val spec: ProviderSpec get() = Providers.spec(provider)

    companion object {
        fun default(): ModelSettings = ModelSettings(
            provider = Providers.default.id,
            baseUrl = Providers.default.defaultBaseUrl,
            model = Providers.default.defaultModel,
        )
    }
}

/**
 * The one place provider/base URL/model live on disk (prefs file [PREFS]). The key is never here; it
 * lives in [dev.pocketagent.secrets.SecretStore].
 *
 * [read] normalizes on the way out, so a value that was hand-edited or written by an older build
 * still yields a URL the adapters can use, and the settings page always shows what will be called.
 */
class ModelConfigStore(private val store: KeyValueStore) {

    /** The three stored strings, exactly as they are (a transaction needs them to roll back). */
    fun snapshot(): Map<String, String> = synchronized(ModelPair.LOCK) {
        buildMap {
            store.get(KEY_PROVIDER)?.let { put(KEY_PROVIDER, it) }
            store.get(KEY_BASE_URL)?.let { put(KEY_BASE_URL, it) }
            store.get(KEY_MODEL)?.let { put(KEY_MODEL, it) }
        }
    }

    /**
     * Puts a snapshot back. A refused commit can still have published its values, so the result is
     * decided by reading the three fields back, not by the write's return value: the pair is
     * restored exactly when the store now holds exactly the snapshot.
     */
    fun restore(snapshot: Map<String, String>): Boolean = synchronized(ModelPair.LOCK) {
        store.putAll(
            snapshot + mapOf(
                // Keys that were absent must become absent again; remove() them after the write.
                KEY_PROVIDER to (snapshot[KEY_PROVIDER] ?: ""),
                KEY_BASE_URL to (snapshot[KEY_BASE_URL] ?: ""),
                KEY_MODEL to (snapshot[KEY_MODEL] ?: ""),
            ),
        )
        for (missing in listOf(KEY_PROVIDER, KEY_BASE_URL, KEY_MODEL).filterNot { snapshot.containsKey(it) }) {
            store.remove(missing)
        }
        KEYS.all { store.get(it) == snapshot[it] }
    }

    /** Set when a failed write could not be rolled back: a pair read now must not be trusted. */
    @Volatile
    private var poisoned = false

    fun thinkingDepth(): ThinkingDepth = ThinkingDepth.fromPreference(store.get(KEY_THINKING_DEPTH))

    fun setThinkingDepth(depth: ThinkingDepth): Boolean = store.putAll(mapOf(KEY_THINKING_DEPTH to depth.name))

    /** The reasoning choice store; one prefs file, so the page and the request read the same bytes. */
    val reasoning: ReasoningStore get() = ReasoningStore(store)

    /**
     * The model [provider]/[model] is configured as. SMC-M owns accounts; until its [ModelRef] arrives, this build
     * has one account per provider, which is exactly the shape the store wants.
     */
    fun ref(provider: String, model: String): ModelRef = ModelRef(accountId = provider, modelId = model)

    /** The main model's chosen level, or null when the provider's own default applies. */
    fun reasoningLevel(): String? {
        val settings = readSettings()
        return reasoning.level(ref(settings.provider, settings.model), ReasoningRole.Main)
    }

    fun read(): ModelSettings = readSettings().let { settings ->
        settings.copy(
            thinkingDepth = thinkingDepth(),
            reasoningLevel = reasoningLevel(),
        )
    }

    private fun readSettings(): ModelSettings {
        if (poisoned) return ModelSettings("deepseek", "repair", "repair", invalid = true)
        val spec = Providers.spec(store.get(KEY_PROVIDER))
        val stored = store.get(KEY_BASE_URL)?.takeIf { it.isNotBlank() }
        val model = store.get(KEY_MODEL)?.takeIf { it.isNotBlank() } ?: spec.defaultModel
        // Genuinely unset: the provider default is the answer.
        if (stored == null) {
            return ModelSettings(
                spec.id,
                Providers.normalize(spec, spec.defaultBaseUrl),
                Providers.normalizeModel(spec, model),
            )
        }
        return try {
            ModelSettings(spec.id, Providers.normalize(spec, stored), Providers.normalizeModel(spec, model))
        } catch (e: ProviderUrlException) {
            // Present but unusable: keep it, mark it, and let the planner refuse to send.
            ModelSettings(spec.id, stored, Providers.normalizeModel(spec, model), invalid = true)
        }
    }

    /**
     * Stores what the user entered, normalized; blanks fall back to the provider's defaults.
     *
     * @throws ProviderUrlException when the address is not a usable http(s) URL — nothing is written
     * in that case, so the previously saved address stays in force.
     * @return the stored settings, or null when a prefs write was refused.
     */
    fun save(provider: String?, baseUrl: String?, model: String?): ModelSettings? {
        val spec = Providers.spec(provider)
        val settings = ModelSettings(
            provider = spec.id,
            baseUrl = Providers.normalize(spec, baseUrl?.takeIf { it.isNotBlank() } ?: spec.defaultBaseUrl),
            model = Providers.normalizeModel(spec, model?.takeIf { it.isNotBlank() } ?: spec.defaultModel),
        )
        // One transaction: the three fields are never observed half-updated (which would pair a new
        // address with the previous key). SharedPreferences still publishes a failed commit to its
        // in-memory map, so the previous values are captured first and put back on refusal.
        val previous = snapshot()
        val written = store.putAll(
            mapOf(
                KEY_PROVIDER to settings.provider,
                KEY_BASE_URL to settings.baseUrl,
                KEY_MODEL to settings.model,
            ),
        )
        if (written) {
            poisoned = false
            return settings.copy(
                thinkingDepth = thinkingDepth(),
                reasoningLevel = reasoningLevel(),
            )
        }
        // If even the restore fails, the stored bytes are not the previous pair; mark it unusable so
        // the planner refuses rather than sending an old key to a half-written address.
        if (!restore(previous)) poisoned = true
        return null
    }

    /** True when anything was ever saved (the legacy migration must not overwrite a newer choice). */
    fun hasSaved(): Boolean = store.get(KEY_PROVIDER) != null || store.get(KEY_BASE_URL) != null || store.get(KEY_MODEL) != null

    fun forget(): Boolean = store.clear()

    companion object {
        const val PREFS = "pocket_agent_model"
        internal val KEYS = listOf(KEY_PROVIDER, KEY_BASE_URL, KEY_MODEL)
        const val KEY_PROVIDER = "provider"
        const val KEY_BASE_URL = "base_url"
        const val KEY_MODEL = "model"
        private const val KEY_THINKING_DEPTH = "thinking_depth"
    }
}
