package dev.pocketagent.voice

import dev.pocketagent.model.Providers
import dev.pocketagent.secrets.SecretStore
import dev.pocketagent.secrets.SpeechCredential

/**
 * Which key a speech request uses. A dedicated `asr` secret wins. When the speech provider is
 * DeepSeek and no separate key was set — and the chat model is also DeepSeek — the chat `llm` key is
 * reused, exactly as the settings page says; nothing else ever borrows a chat key.
 */
class VoiceKeys(
    private val secrets: SecretStore,
    private val chatProvider: () -> String,
) {
    fun forProvider(spec: AsrProviderSpec): SpeechCredential? {
        secrets.get(SecretStore.ASR)?.takeIf { it.isNotBlank() }?.let { return SpeechCredential(it) }
        val reusesChatKey = spec.flavor == AsrFlavor.DeepSeek && chatProvider() == Providers.DEEPSEEK
        return if (reusesChatKey) {
            secrets.get(SecretStore.LLM)?.takeIf { it.isNotBlank() }?.let(::SpeechCredential)
        } else {
            null
        }
    }

    fun hasDedicatedKey(): Boolean = secrets.get(SecretStore.ASR)?.isNotBlank() == true
}
