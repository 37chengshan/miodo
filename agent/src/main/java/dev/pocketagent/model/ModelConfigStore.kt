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

    fun read(): ModelSettings {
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
        // address with the previous key).
        val written = store.putAll(
            mapOf(
                KEY_PROVIDER to settings.provider,
                KEY_BASE_URL to settings.baseUrl,
                KEY_MODEL to settings.model,
            ),
        )
        return if (written) settings else null
    }

    /** True when anything was ever saved (the legacy migration must not overwrite a newer choice). */
    fun hasSaved(): Boolean = store.get(KEY_PROVIDER) != null || store.get(KEY_BASE_URL) != null || store.get(KEY_MODEL) != null

    fun forget(): Boolean = store.clear()

    companion object {
        const val PREFS = "pocket_agent_model"
        const val KEY_PROVIDER = "provider"
        const val KEY_BASE_URL = "base_url"
        const val KEY_MODEL = "model"
    }
}
