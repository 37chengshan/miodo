package dev.pocketagent.model

import dev.pocketagent.secrets.SecretStore
import dev.pocketagent.secrets.SecretStoreException

/** Outcome of a settings save; [Rejected.message] is safe to show and never contains the key. */
sealed interface ModelSaveResult {
    data object Saved : ModelSaveResult
    data class Rejected(val message: String) : ModelSaveResult
}

/**
 * The one place that changes the model address/key pair.
 *
 * Order matters: the key is stored first, then the address/model (one transaction). The planner
 * reads both as a snapshot under the same lock, so writing the address first would briefly pair the
 * new host with the old key — and the old key would be sent there.
 *
 * Rollback is exact: only what this call changed is undone. A blank key means the secret was never
 * touched, so a failed configuration write must not remove or rewrite it (a temporarily unreadable
 * key is still the user's key).
 */
class ModelSaver(
    private val config: ModelConfigStore,
    private val secrets: SecretStore,
) {
    fun save(provider: String?, baseUrl: String?, model: String?, key: String?): ModelSaveResult =
        synchronized(ModelPair.LOCK) { saveLocked(provider, baseUrl, model, key) }

    private fun saveLocked(provider: String?, baseUrl: String?, model: String?, key: String?): ModelSaveResult {
        val keyToStore = key?.trim()?.takeIf { it.isNotEmpty() }
        keyToStore?.let { ApiKey.problem(it) }?.let { return ModelSaveResult.Rejected(it) }
        val target = Providers.spec(provider)
        val normalized = try {
            Providers.normalize(target, baseUrl)
        } catch (e: ProviderUrlException) {
            return ModelSaveResult.Rejected("地址不对，应该是 http(s):// 开头的地址")
        }

        // Only a save that actually writes a key can need a rollback.
        val previousKey = if (keyToStore != null) secrets.get(SecretStore.LLM) else null
        var keyWritten = false
        if (keyToStore != null) {
            try {
                secrets.put(SecretStore.LLM, keyToStore)
                keyWritten = true
            } catch (e: SecretStoreException) {
                // The store restores its previous ciphertext on a refused write; restore the plaintext
                // too if it had been readable, so the saved pair is exactly what it was.
                if (previousKey != null) runCatching { secrets.put(SecretStore.LLM, previousKey) }
                return ModelSaveResult.Rejected("密钥没能保存，请重试")
            }
        }

        val saved = config.save(target.id, normalized, model)
        if (saved == null) {
            if (keyWritten) {
                runCatching {
                    if (previousKey == null) secrets.remove(SecretStore.LLM)
                    else secrets.put(SecretStore.LLM, previousKey)
                }
            }
            return ModelSaveResult.Rejected("设置没能保存，请重试")
        }
        return ModelSaveResult.Saved
    }
}
