package dev.pocketagent.model

import dev.pocketagent.secrets.KeyValueStore

/** What the settings page owns: which provider, which base URL, which model. The key is separate. */
data class ModelSettings(
    val provider: String,
    val baseUrl: String,
    val model: String,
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
        val stored = store.get(KEY_BASE_URL)?.takeIf { it.isNotBlank() } ?: spec.defaultBaseUrl
        // A hand-edited or half-written URL must not break the planner: fall back to the default.
        val baseUrl = try {
            Providers.normalize(spec, stored)
        } catch (e: ProviderUrlException) {
            Providers.normalize(spec, spec.defaultBaseUrl)
        }
        val model = store.get(KEY_MODEL)?.takeIf { it.isNotBlank() } ?: spec.defaultModel
        return ModelSettings(spec.id, baseUrl, Providers.normalizeModel(spec, model))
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
        val providerWritten = store.put(KEY_PROVIDER, settings.provider)
        val baseWritten = store.put(KEY_BASE_URL, settings.baseUrl)
        val modelWritten = store.put(KEY_MODEL, settings.model)
        return if (providerWritten && baseWritten && modelWritten) settings else null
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
