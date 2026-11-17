package dev.pocketagent.model

import android.content.Context
import dev.pocketagent.secrets.KeyValueStore
import dev.pocketagent.secrets.PrefsKeyValueStore
import dev.pocketagent.secrets.SecretState
import dev.pocketagent.secrets.SecretStore
import dev.pocketagent.secrets.SecretStoreException

/**
 * Moves the pre-1.0 plaintext key into [SecretStore], then deletes every legacy copy.
 *
 * Two legacy files exist: `llm` (the appui settings page of the prototype) and `pocket_agent_llm`
 * (the old `LlmConfig.fromPrefs`). Safety rules, all of them regression-tested:
 *
 * - **A key travels only with its own address.** The address/model come from the very record that
 *   holds the key. When the two files name different servers, everything is kept for the user to
 *   resolve — records are never combined and never cleared.
 * - **A bare key (no address) is never paired with a default host.** Nothing is written, so the
 *   record stays retryable instead of being wedged behind a half-migrated default.
 * - **A temporarily unreadable stored key defers the migration.** Overwriting it with the old key
 *   would destroy the newer credential.
 * - **Clear only after a durable write.** An encryption failure or a refused prefs write keeps the
 *   plaintext for the next start.
 * - **One lock.** Runs under [ModelPair.LOCK], so a concurrent settings save cannot interleave a
 *   different address between the checks and the key write.
 */
object LegacyModelMigration {

    const val PREFS = "llm"
    const val POCKET_PREFS = "pocket_agent_llm"
    const val KEY_BASE_URL = "base_url"
    const val KEY_API_KEY = "api_key"
    const val KEY_MODEL = "model"

    private class Record(
        val store: KeyValueStore,
        val baseUrl: String?,
        val model: String?,
        val key: String?,
    ) {
        /** The stored address as the planner would see it, or null when it is missing/unusable. */
        fun readableAddress(): String? =
            baseUrl?.let { runCatching { Providers.normalize(Providers.detect(it), it) }.getOrNull() }
    }

    /**
     * Returns true when a plaintext key was found and is no longer stored in plaintext (moved into
     * [secrets], or superseded by a newer key that was already there).
     */
    fun migrate(legacyStores: List<KeyValueStore>, config: ModelConfigStore, secrets: SecretStore): Boolean =
        synchronized(ModelPair.LOCK) { migrateLocked(legacyStores, config, secrets) }

    private fun migrateLocked(
        legacyStores: List<KeyValueStore>,
        config: ModelConfigStore,
        secrets: SecretStore,
    ): Boolean {
        val records = legacyStores.mapNotNull { store -> read(store) }
        if (records.isEmpty()) return false
        val stores = records.map { it.store }

        val addresses = records.mapNotNull { it.readableAddress() }.distinct()
        val conflictingAddresses = addresses.size > 1
        val keyRecord = records.firstOrNull { it.key != null }

        // Nothing secret: move the address/model, then drop the leftovers.
        if (keyRecord == null) {
            if (!config.hasSaved()) {
                val record = records.firstOrNull { it.baseUrl != null } ?: return false
                val spec = Providers.detect(record.baseUrl)
                val written = try {
                    config.save(spec.id, record.baseUrl, record.model ?: spec.defaultModel)
                } catch (e: ProviderUrlException) {
                    null
                }
                if (written == null) return false
            }
            clearAll(stores)
            return false
        }

        // A key with no address cannot be paired with anything; keep it for the user (retryable).
        val keyAddress = keyRecord.readableAddress() ?: return false
        // Two legacy files, two servers: combining them would attach one key to the other's host.
        if (conflictingAddresses) return false

        if (!config.hasSaved()) {
            val spec = Providers.detect(keyRecord.baseUrl)
            val written = try {
                config.save(spec.id, keyRecord.baseUrl, keyRecord.model ?: spec.defaultModel)
            } catch (e: ProviderUrlException) {
                null
            }
            if (written == null) return false
        } else if (config.read().baseUrl != keyAddress) {
            // The saved configuration points somewhere else: the old key stays where it is.
            return false
        }

        when (secrets.state(SecretStore.LLM)) {
            is SecretState.Readable -> {
                // A key saved by the new settings page is newer than this leftover.
                clearAll(stores)
                return true
            }

            SecretState.Unreadable -> {
                // Present but unreadable right now: overwriting it would destroy the newer key.
                return false
            }

            SecretState.Absent -> Unit
        }

        val moved = try {
            secrets.put(SecretStore.LLM, keyRecord.key!!)
            true
        } catch (e: SecretStoreException) {
            false
        }
        if (moved) clearAll(stores)
        return moved
    }

    private fun read(store: KeyValueStore): Record? {
        val base = store.get(KEY_BASE_URL)
        val model = store.get(KEY_MODEL)
        val key = store.get(KEY_API_KEY)?.takeIf { it.isNotBlank() }
        return if (base == null && model == null && key == null) null
        else Record(store, base, model, key)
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
