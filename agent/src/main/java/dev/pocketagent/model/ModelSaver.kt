package dev.pocketagent.model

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
 * Order matters: the key is stored first, then the address/model. The planner reads both on every
 * plan, so writing the address first would briefly pair the new host with the old key — and the old
 * key would be sent there. If the config write fails afterwards, the previous key is put back, so
 * the visible state is always one consistent pair.
 *
 * A key with characters OkHttp refuses (newline, non-ASCII) is rejected here, before it is stored:
 * OkHttp's exception message contains the header value, i.e. the key.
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
        val previousKey = secrets.get(SecretStore.LLM)
        if (keyToStore == null && previousKey != null && !Providers.sameOrigin(config.read().baseUrl, normalized)) {
            return ModelSaveResult.Rejected(SaveProblem.NewAddressNeedsKey)
        }
        if (keyToStore != null) {
            try {
                secrets.put(SecretStore.LLM, keyToStore)
            } catch (e: SecretStoreException) {
                return ModelSaveResult.Rejected(SaveProblem.KeyNotSaved)
            }
        }
        val saved = config.save(target.id, normalized, model)
        if (saved == null) {
            runCatching {
                if (previousKey == null) secrets.remove(SecretStore.LLM)
                else secrets.put(SecretStore.LLM, previousKey)
            }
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
