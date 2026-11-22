package dev.pocketagent.voice

import dev.pocketagent.model.Providers
import dev.pocketagent.model.ProviderUrlException
import dev.pocketagent.secrets.SecretStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceSettingsTest {

    private val prefs = MemoryKeyValueStore()
    private val settings = VoiceSettings(prefs)

    @Test
    fun defaultsAreAutoWithDeepSeek() {
        assertEquals(VoiceMode.Auto, settings.mode)
        assertEquals(AsrProviders.DEEPSEEK, settings.provider)
        assertEquals("https://api.deepseek.com/v1", settings.baseUrl)
        assertEquals("DeepSeek sends no model field", "", settings.model)
        assertEquals("https://api.deepseek.com/v1/tools/asr", settings.endpoint())
    }

    @Test
    fun modeAndProviderRoundTrip() {
        settings.mode = VoiceMode.OnDevice
        settings.provider = AsrProviders.GROQ
        assertEquals(VoiceMode.OnDevice, settings.mode)
        assertEquals(AsrProviders.GROQ, settings.provider)
        assertEquals("https://api.groq.com/openai/v1", settings.baseUrl)
        assertEquals("whisper-large-v3-turbo", settings.model)
        assertEquals("https://api.groq.com/openai/v1/audio/transcriptions", settings.endpoint())
    }

    @Test
    fun anUnknownProviderFallsBackToTheDefault() {
        prefs.put(VoiceSettings.KEY_PROVIDER, "nope")
        assertEquals(AsrProviders.DEEPSEEK, settings.provider)
    }

    @Test
    fun aPastedEndpointIsNormalizedToABaseUrl() {
        settings.provider = AsrProviders.OPENAI
        settings.baseUrl = "https://api.openai.com/v1/audio/transcriptions"
        assertEquals("https://api.openai.com/v1", settings.baseUrl)
        assertEquals("https://api.openai.com/v1/audio/transcriptions", settings.endpoint())
    }

    @Test
    fun anUnusableAddressIsRejected() {
        assertThrows(ProviderUrlException::class.java) { settings.baseUrl = "ftp://nope" }
        assertEquals("https://api.deepseek.com/v1", settings.baseUrl)
    }

    @Test
    fun anUnreadableModeFallsBackToAuto() {
        prefs.put(VoiceSettings.KEY_MODE, "SPACESHIP")
        assertEquals(VoiceMode.Auto, settings.mode)
    }
}

class VoiceKeysTest {

    private val prefs = MemoryKeyValueStore()
    private val secrets = SecretStore(prefs, AesGcmCrypto())
    private var chatProvider: String = Providers.DEEPSEEK
    private val keys = VoiceKeys(secrets) { chatProvider }

    @Test
    fun aDedicatedAsrKeyWinsEverywhere() {
        secrets.put(SecretStore.ASR, "sk-test-asr")
        secrets.put(SecretStore.LLM, "sk-test-chat")
        assertEquals("sk-test-asr", keys.forProvider(AsrProviders.deepSeek)?.value)
        assertEquals("sk-test-asr", keys.forProvider(AsrProviders.openAi)?.value)
        assertTrue(keys.hasDedicatedKey())
    }

    @Test
    fun deepSeekSpeechMayReuseTheDeepSeekChatKey() {
        secrets.put(SecretStore.LLM, "sk-test-chat")
        assertEquals("sk-test-chat", keys.forProvider(AsrProviders.deepSeek)?.value)
        assertFalse(keys.hasDedicatedKey())
    }

    @Test
    fun theChatKeyIsNeverBorrowedForAnotherProvider() {
        secrets.put(SecretStore.LLM, "sk-test-chat")
        assertNull("an OpenAI speech provider must not use a DeepSeek key", keys.forProvider(AsrProviders.openAi))
        assertNull(keys.forProvider(AsrProviders.groq))
    }

    @Test
    fun noReuseWhenTheChatModelIsNotDeepSeek() {
        secrets.put(SecretStore.LLM, "sk-test-chat")
        chatProvider = Providers.OPENAI
        assertNull(keys.forProvider(AsrProviders.deepSeek))
    }

    @Test
    fun noKeysAtAll() {
        assertNull(keys.forProvider(AsrProviders.deepSeek))
        assertNull(keys.forProvider(AsrProviders.openAi))
    }
}
