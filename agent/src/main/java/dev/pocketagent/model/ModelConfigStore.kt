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
        val baseUrl = store.get(KEY_BASE_URL)?.takeIf { it.isNotBlank() } ?: spec.defaultBaseUrl
        val model = store.get(KEY_MODEL)?.takeIf { it.isNotBlank() } ?: spec.defaultModel
        return ModelSettings(spec.id, Providers.normalize(spec, baseUrl), Providers.normalizeModel(spec, model))
    }

    /** Stores what the user entered, normalized; blanks fall back to the provider's defaults. */
    fun save(provider: String?, baseUrl: String?, model: String?): ModelSettings {
        val spec = Providers.spec(provider)
        val settings = ModelSettings(
            provider = spec.id,
            baseUrl = Providers.normalize(spec, baseUrl?.takeIf { it.isNotBlank() } ?: spec.defaultBaseUrl),
            model = Providers.normalizeModel(spec, model?.takeIf { it.isNotBlank() } ?: spec.defaultModel),
        )
        store.put(KEY_PROVIDER, settings.provider)
        store.put(KEY_BASE_URL, settings.baseUrl)
        store.put(KEY_MODEL, settings.model)
        return settings
    }

    /** True when anything was ever saved (the legacy migration must not overwrite a newer choice). */
    fun hasSaved(): Boolean = store.get(KEY_PROVIDER) != null || store.get(KEY_BASE_URL) != null || store.get(KEY_MODEL) != null

    fun forget() = store.clear()

    companion object {
        const val PREFS = "pocket_agent_model"
        const val KEY_PROVIDER = "provider"
        const val KEY_BASE_URL = "base_url"
        const val KEY_MODEL = "model"
    }
}
