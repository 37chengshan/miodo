package dev.pocketagent.model

import android.content.Context
import dev.pocketagent.secrets.KeyValueStore
import dev.pocketagent.secrets.PrefsKeyValueStore
import dev.pocketagent.secrets.SecretStore
import dev.pocketagent.secrets.SecretStoreException

/**
 * Moves the pre-1.0 plaintext key out of the old `llm` prefs file into [SecretStore], then deletes
 * the old file so no plaintext copy of the key survives on disk.
 *
 * Runs on every start; it is idempotent and cheap (a few string reads). Two rules it never breaks:
 * - the user's only copy of a working key is never dropped: if encryption fails (keystore broken),
 *   the plaintext stays and the next start retries;
 * - a config saved by the new settings page is never overwritten by an old one.
 */
object LegacyModelMigration {

    const val PREFS = "llm"
    const val KEY_BASE_URL = "base_url"
    const val KEY_API_KEY = "api_key"
    const val KEY_MODEL = "model"

    /**
     * Returns true when a plaintext key was found and is no longer stored in plaintext (moved into
     * [secrets], or superseded by a newer key that was already there).
     */
    fun migrate(legacy: KeyValueStore, config: ModelConfigStore, secrets: SecretStore): Boolean {
        val baseUrl = legacy.get(KEY_BASE_URL)
        val model = legacy.get(KEY_MODEL)
        val plaintext = legacy.get(KEY_API_KEY)?.takeIf { it.isNotBlank() }
        if (baseUrl == null && model == null && plaintext == null) return false

        if (!config.hasSaved()) {
            val spec = Providers.detect(baseUrl)
            config.save(spec.id, baseUrl ?: spec.defaultBaseUrl, model ?: spec.defaultModel)
        }
        if (plaintext == null) {
            legacy.clear()
            return false
        }
        if (secrets.get(SecretStore.LLM) != null) {
            // A key saved by the new settings page is newer than this leftover; drop the plaintext.
            legacy.clear()
            return true
        }
        val moved = try {
            secrets.put(SecretStore.LLM, plaintext)
            true
        } catch (e: SecretStoreException) {
            // Keystore unavailable: keep the plaintext for a later attempt rather than lose the key.
            false
        }
        if (moved) legacy.clear()
        return moved
    }

    /** Android entry point: old `llm` prefs -> config store + secret store. */
    fun migrateFrom(context: Context, secrets: SecretStore = ModelStorage.secrets(context)): Boolean {
        val legacy = PrefsKeyValueStore(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE))
        return migrate(legacy, ModelStorage.config(context), secrets)
    }
}

/** Android wiring: every store the model settings and the planner share, built from a Context. */
object ModelStorage {

    fun secrets(context: Context): SecretStore = SecretStore(
        PrefsKeyValueStore(context.getSharedPreferences(SecretStore.PREFS, Context.MODE_PRIVATE)),
        dev.pocketagent.secrets.AndroidKeystoreCrypto(),
    )

    fun config(context: Context): ModelConfigStore = ModelConfigStore(
        PrefsKeyValueStore(context.getSharedPreferences(ModelConfigStore.PREFS, Context.MODE_PRIVATE)),
    )

    fun settings(context: Context): ModelSettings = config(context).read()

    /** The saved key, or null when none is stored (or the stored one no longer decrypts). */
    fun apiKey(context: Context): String? = secrets(context).get(SecretStore.LLM)
}
