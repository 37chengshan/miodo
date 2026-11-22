package dev.pocketagent.voice

import dev.pocketagent.model.Providers
import dev.pocketagent.secrets.SecretStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FIX1's security findings: a credential saved for one service must not be spendable at another
 * origin just because the TTS URL box changed.
 */
class TtsCredentialTest {

    private fun store(
        asr: String? = null,
        llm: String? = null,
        tts: String? = null,
    ): SecretStore {
        val prefs = MemoryKeyValueStore()
        val secrets = SecretStore(prefs, AesGcmCrypto())
        asr?.let { secrets.put(SecretStore.ASR, it) }
        llm?.let { secrets.put(SecretStore.LLM, it) }
        tts?.let { secrets.put(TtsCredentials.TTS_SECRET_ID, it) }
        return secrets
    }

    private fun creds(secrets: SecretStore, chat: String = Providers.DEEPSEEK) =
        TtsCredentials(secrets, chatProvider = { chat })

    @Test
    fun aDedicatedTtsKeyIsUsedForAnyConfiguredHost() {
        val c = creds(store(tts = "sk-tts-only"))
        assertEquals("sk-tts-only", c.forTts("https://tts.example.com", AsrProviders.DEEPSEEK)?.value)
        assertEquals("sk-tts-only", c.forTts("https://api.deepseek.com/v1", AsrProviders.DEEPSEEK)?.value)
    }

    @Test
    fun theDeepSeekChatKeyIsUsedOnlyForTheDeepSeekOrigin() {
        val c = creds(store(llm = "sk-chat"))
        assertEquals("sk-chat", c.forTts("https://api.deepseek.com/v1", AsrProviders.DEEPSEEK)?.value)
        assertNull(
            "a chat bearer must not travel to another host",
            c.forTts("https://evil.example.com/v1", AsrProviders.DEEPSEEK),
        )
        assertNull("and not over plain http either", c.forTts("http://api.deepseek.com/v1", AsrProviders.DEEPSEEK)?.value)
    }

    @Test
    fun anAsrKeyIsBorrowedOnlyWhenItWasConfiguredForDeepSeek() {
        // The user set up Groq ASR with its own key: that key belongs to Groq.
        val groq = creds(store(asr = "sk-groq"))
        assertNull(groq.forTts("https://api.deepseek.com/v1", AsrProviders.GROQ)?.value)
        val deepSeekAsr = creds(store(asr = "sk-asr-ds"))
        assertEquals("sk-asr-ds", deepSeekAsr.forTts("https://api.deepseek.com/v1", AsrProviders.DEEPSEEK)?.value)
    }

    @Test
    fun aSubdomainIsNotTheSameOriginAsTheApiHost() {
        val c = creds(store(llm = "sk-chat"))
        assertTrue(c.isDeepSeekOrigin("https://api.deepseek.com/v1"))
        assertFalse("a lookalike host ends with our name but is not ours", c.isDeepSeekOrigin("https://api.deepseek.com.evil.test/v1"))
        assertFalse(c.isDeepSeekOrigin("https://not-api.deepseek.com/v1"))
        assertFalse(c.isDeepSeekOrigin("http://api.deepseek.com"))
        assertFalse(c.isDeepSeekOrigin("not a url"))
    }

    @Test
    fun withNoStoredCredentialThereIsNoKey() {
        assertNull(creds(store()).forTts("https://api.deepseek.com/v1", AsrProviders.DEEPSEEK)?.value)
    }
}

/** FIX1's SystemTts fixes: chunking, language selection, and one-way terminal states. */
class SystemTtsFix1Test {

    private val longText = buildString {
        repeat(50) { append("这是一句用来测试长度上限的中文句子。") }
    }

    @Test
    fun textLongerThanThePlatformLimitIsSplitAndSpeaksAsOneSentence() {
        val fake = FakeSpeechEngine().apply { maxLength = 64 }
        val playback = SystemTts(fake).speak(longText)
        assertEquals("the first chunk went out", 1, fake.texts.size)
        assertTrue("a chunk is within the platform limit", fake.texts[0].length <= 64)

        // A chunk boundary is not the end of the sentence: `Done` only after the last chunk.
        var rounds = 0
        while (playback.state.value != PlaybackState.Done && rounds++ < 100) fake.done()
        assertEquals(PlaybackState.Done, playback.state.value)
        assertEquals("nothing was dropped", longText, fake.texts.joinToString(""))
        assertTrue("it was actually split", fake.texts.size > 1)
    }

    @Test
    fun theRequestedLocaleIsSelectedNotMerelyQueried() {
        val fake = FakeSpeechEngine()
        SystemTts(fake).speak("你好")
        assertEquals("querying support is not selecting it", java.util.Locale.SIMPLIFIED_CHINESE, fake.languageSelected)
    }

    @Test
    fun aVoiceNameTheEngineDoesNotHaveIsIgnoredRatherThanFailing() {
        // A cloud id (`stella`) reaching the platform would make setVoice fail before speak().
        val fake = FakeSpeechEngine()
        SystemTts(fake).speak("你好", "stella")
        assertTrue("the utterance still went out", fake.texts.isNotEmpty())
        assertEquals("no foreign voice was requested", listOf<String?>(null), fake.voicesAsked)
    }

    @Test
    fun anExplicitSystemVoiceIsPassedThrough() {
        val fake = FakeSpeechEngine()
        SystemTts(fake).speak("你好", "zh-cn-x-ccc-local")
        assertEquals(listOf<String?>("zh-cn-x-ccc-local"), fake.voicesAsked)
    }

    @Test
    fun aCallbackThatRacesStopCannotPublishTerminalAfterIt() {
        val fake = FakeSpeechEngine()
        val tts = SystemTts(fake)
        val playback = tts.speak("你好")
        fake.start()
        playback.stop()
        // The engine's own completion arrives afterwards: it must not revive the sentence.
        runCatching { fake.done() }
        assertEquals(PlaybackState.Stopped, playback.state.value)
        playback.stop()
        assertEquals("stop is idempotent", 1, fake.stops)
    }

    @Test
    fun stoppingAfterDoneDoesNotPublishASecondTerminalState() {
        val fake = FakeSpeechEngine()
        val playback = SystemTts(fake).speak("你好")
        fake.start()
        fake.done()
        assertEquals(PlaybackState.Done, playback.state.value)
        playback.stop()
        assertEquals("Done stands: a finished sentence is not 'stopped'", PlaybackState.Done, playback.state.value)
    }
}
