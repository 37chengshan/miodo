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
        keyToStore?.let { ApiKey.problem(it) }?.let { return ModelSaveResult.Rejected(it) }
        val target = Providers.spec(provider)
        val normalized = try {
            Providers.normalize(target, baseUrl)
        } catch (e: ProviderUrlException) {
            return ModelSaveResult.Rejected("地址不对，应该是 http(s):// 开头的地址")
        }
        val previousKey = secrets.get(SecretStore.LLM)
        if (keyToStore != null) {
            try {
                secrets.put(SecretStore.LLM, keyToStore)
            } catch (e: SecretStoreException) {
                return ModelSaveResult.Rejected("密钥没能保存，请重试")
            }
        }
        val saved = config.save(target.id, normalized, model)
        if (saved == null) {
            runCatching {
                if (previousKey == null) secrets.remove(SecretStore.LLM)
                else secrets.put(SecretStore.LLM, previousKey)
            }
            return ModelSaveResult.Rejected("设置没能保存，请重试")
        }
        return ModelSaveResult.Saved
    }
}
