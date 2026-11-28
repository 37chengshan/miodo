package dev.pocketagent.model

import dev.pocketagent.secrets.SecretSnapshot
import dev.pocketagent.secrets.SecretState
import dev.pocketagent.secrets.SecretStore
import dev.pocketagent.secrets.SecretStoreException

/** Outcome of a settings save; a rejection is a reason, never text that could carry the key. */
sealed interface ModelSaveResult {
    data object Saved : ModelSaveResult
    data class Rejected(val reason: SaveProblem) : ModelSaveResult
}

enum class SaveProblem {
    KeyEmpty, KeyTooLong, KeyBadCharacters,
    BadAddress,

    /** The address moved to another origin and no key came with it: the stored key never follows. */
    NewAddressNeedsKey,
    KeyNotSaved, ConfigNotSaved,
}

internal fun ApiKey.Problem.asSaveProblem() = when (this) {
    ApiKey.Problem.Empty -> SaveProblem.KeyEmpty
    ApiKey.Problem.TooLong -> SaveProblem.KeyTooLong
    ApiKey.Problem.BadCharacters -> SaveProblem.KeyBadCharacters
}

/**
 * The one place that changes the model address/key pair.
 *
 * Order matters: the key is stored first, then the address/model (one transaction). The planner
 * reads both as a snapshot under the same lock, so writing the address first would briefly pair the
 * new host with the old key — and the old key would be sent there.
 *
 * Two more rules keep a stored key from following the user to a host they did not type it for:
 * - moving to a different origin (scheme + host + port) without a new key is rejected;
 * - that check asks whether a key *entry* exists, not whether it decrypts right now — an entry that
 *   is momentarily unreadable is still the user's key and would be paired with the new address on
 *   the next successful read.
 *
 * Rollback is exact: only what this call changed is undone. A blank key means the secret was never
 * touched, so a failed configuration write must not remove or rewrite it.
 */
class ModelSaver(
    private val config: ModelConfigStore,
    private val secrets: SecretStore,
) {
    fun save(provider: String?, baseUrl: String?, model: String?, key: String?): ModelSaveResult =
        synchronized(ModelPair.LOCK) { saveLocked(provider, baseUrl, model, key) }

    private fun saveLocked(provider: String?, baseUrl: String?, model: String?, key: String?): ModelSaveResult {
        val keyToStore = key?.trim()?.takeIf { it.isNotEmpty() }
        keyToStore?.let { ApiKey.problem(it) }?.let { return ModelSaveResult.Rejected(it.asSaveProblem()) }
        val target = Providers.spec(provider)
        val normalized = try {
            Providers.normalize(target, baseUrl)
        } catch (e: ProviderUrlException) {
            return ModelSaveResult.Rejected(SaveProblem.BadAddress)
        }

        // "Has a key" means an entry exists, readable or not: an unreadable one comes back later.
        val hasStoredKey = secrets.state(SecretStore.LLM) != SecretState.Absent
        val carriesKey = keyToStore != null || hasStoredKey
        if (carriesKey && !Providers.isCredentialSafe(normalized)) {
            // The legacy form gets the same plain-HTTP refusal as the account page (review risk route A).
            return ModelSaveResult.Rejected(SaveProblem.BadAddress)
        }
        if (keyToStore == null && hasStoredKey && !Providers.sameOrigin(config.read().baseUrl, normalized)) {
            return ModelSaveResult.Rejected(SaveProblem.NewAddressNeedsKey)
        }

        // Only a save that actually writes a key can need a rollback, and the rollback restores the
        // *ciphertext*: the plaintext is not always readable (an entry can be temporarily unreadable)
        // and a decrypt/encrypt round trip is not the same bytes.
        val snapshot = if (keyToStore != null) secrets.snapshot(SecretStore.LLM) else null
        if (snapshot is SecretSnapshot.Unreadable) {
            // Replacing it now would destroy a key that may simply be unreadable this minute.
            return ModelSaveResult.Rejected(SaveProblem.KeyNotSaved)
        }
        if (keyToStore != null) {
            try {
                secrets.put(SecretStore.LLM, keyToStore)
            } catch (e: SecretStoreException) {
                // The store already put its own previous ciphertext back; do it once more from the
                // snapshot so a store that lost it (unexpected failure) cannot lose the key either.
                runCatching { secrets.restore(SecretStore.LLM, snapshot) }
                return ModelSaveResult.Rejected(SaveProblem.KeyNotSaved)
            }
        }

        val saved = config.save(target.id, normalized, model)
        if (saved == null) {
            // The configuration write failed; its own store restored (or failed to restore) the
            // previous values. Put the key snapshot back so the pair is never "new address, old key".
            if (keyToStore != null) runCatching { secrets.restore(SecretStore.LLM, snapshot) }
            return ModelSaveResult.Rejected(SaveProblem.ConfigNotSaved)
        }
        return ModelSaveResult.Saved
    }

    /**
     * The key a settings-page probe (test / list models) may send to [baseUrl] for [provider]:
     * the one just typed, or else the stored one — but only while the form still points at the
     * origin it was saved with. null means "ask for a key"; [typedKey] is not validated here.
     */
    fun keyForProbe(provider: String?, baseUrl: String?, typedKey: String?): String? {
        typedKey?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        val target = try {
            Providers.normalize(Providers.spec(provider), baseUrl)
        } catch (e: ProviderUrlException) {
            return null
        }
        return synchronized(ModelPair.LOCK) {
            if (Providers.sameOrigin(config.read().baseUrl, target)) secrets.get(SecretStore.LLM) else null
        }
    }
}
