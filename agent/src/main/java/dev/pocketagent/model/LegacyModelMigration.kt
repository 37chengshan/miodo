package dev.pocketagent.model

import android.content.Context
import dev.pocketagent.secrets.KeyValueStore
import dev.pocketagent.secrets.PrefsKeyValueStore
import dev.pocketagent.secrets.SecretStore
import dev.pocketagent.secrets.SecretStoreException

/**
 * Moves the pre-1.0 plaintext key into [SecretStore], then deletes every legacy copy.
 *
 * Two legacy files exist: `llm` (the appui settings page of the prototype) and `pocket_agent_llm`
 * (the old `LlmConfig.fromPrefs`). The first one with content wins; a key found only in the second
 * is still migrated. Both are cleared once the key is safely stored.
 *
 * The key is only ever attached to the address it was saved with:
 * - no config yet → the legacy address/model are written first, then the key (same call, same pair);
 * - a newer config exists → its address must equal the legacy address, otherwise the plaintext key
 *   is left alone (attaching an old key to a new host would send it there).
 *
 * Two failures never lose data: an encryption failure or a refused prefs write keeps the plaintext
 * for the next start. Runs on every launch and is idempotent.
 */
object LegacyModelMigration {

    const val PREFS = "llm"
    const val POCKET_PREFS = "pocket_agent_llm"
    const val KEY_BASE_URL = "base_url"
    const val KEY_API_KEY = "api_key"
    const val KEY_MODEL = "model"

    private class Legacy(val baseUrl: String?, val model: String?, val key: String?)

    /**
     * Returns true when a plaintext key was found and is no longer stored in plaintext (moved into
     * [secrets], or superseded by a newer key that was already there).
     *
     * @param legacyStores in priority order (the first non-empty one supplies the address/model;
     * the first key found anywhere is the one migrated).
     */
    fun migrate(legacyStores: List<KeyValueStore>, config: ModelConfigStore, secrets: SecretStore): Boolean {
        val records = legacyStores.mapNotNull { store -> read(store)?.let { store to it } }
        if (records.isEmpty()) return false
        val (_, primary) = records.first()
        val key = records.firstNotNullOfOrNull { it.second.key }

        if (!config.hasSaved()) {
            val spec = Providers.detect(primary.baseUrl)
            val written = try {
                config.save(
                    spec.id,
                    primary.baseUrl ?: spec.defaultBaseUrl,
                    primary.model ?: spec.defaultModel,
                )
            } catch (e: ProviderUrlException) {
                null
            }
            // An unusable old address or a refused write: touch nothing, migrate nothing.
            if (written == null) return false
        } else {
            // The saved config may be newer than the legacy record; the key only travels with its
            // own address.
            val saved = config.read()
            val legacyAddress = primary.baseUrl?.let {
                runCatching { Providers.normalize(Providers.detect(it), it) }.getOrNull()
            } ?: return false
            if (saved.baseUrl != legacyAddress) return false
            if (key == null) {
                clearAll(records.map { it.first })
                return false
            }
        }

        if (key == null) {
            clearAll(records.map { it.first })
            return false
        }
        if (secrets.get(SecretStore.LLM) != null) {
            // A key saved by the new settings page is newer than this leftover.
            clearAll(records.map { it.first })
            return true
        }
        val moved = try {
            secrets.put(SecretStore.LLM, key)
            true
        } catch (e: SecretStoreException) {
            // Keystore unavailable: the plaintext stays, the next start retries.
            false
        }
        if (moved) clearAll(records.map { it.first })
        return moved
    }

    private fun read(store: KeyValueStore): Legacy? {
        val base = store.get(KEY_BASE_URL)
        val model = store.get(KEY_MODEL)
        val key = store.get(KEY_API_KEY)?.takeIf { it.isNotBlank() }
        return if (base == null && model == null && key == null) null else Legacy(base, model, key)
    }

    /** Only called after the key is durably stored; a refused clear just means "try again later". */
    private fun clearAll(stores: List<KeyValueStore>) {
        for (store in stores) store.clear()
    }

    /** Android entry point: both legacy files -> config store + secret store. */
    fun migrateFrom(context: Context, secrets: SecretStore = ModelStorage.secrets(context)): Boolean =
        migrate(
            listOf(
                PrefsKeyValueStore(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)),
                PrefsKeyValueStore(context.getSharedPreferences(POCKET_PREFS, Context.MODE_PRIVATE)),
            ),
            ModelStorage.config(context),
            secrets,
        )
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
