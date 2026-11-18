package dev.pocketagent.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The parts of the speaking path a JVM can check without audio: content-type parsing, the head
 * counter, the level windows, the settings round-trip and the endpoint normalizer.
 */
class TtsContractTest {

    @Test
    fun theDocumentedContentTypeIsParsedWhole() {
        val format = PcmFormat.parse("audio/pcm; rate=24000; encoding=signed-integer; bits=16; channels=1")!!
        assertEquals(24_000, format.rate)
        assertEquals(16, format.bits)
        assertEquals(1, format.channels)
        assertTrue(format.usable())
    }

    @Test
    fun parametersAreCaseAndQuoteInsensitive() {
        val format = PcmFormat.parse("""Audio/PCM; Rate="16000"; CHANNELS=1; BITS=16""")!!
        assertEquals(16_000, format.rate)
        assertTrue(format.usable())
    }

    @Test
    fun aMissingRateIsTheServiceDefault() {
        assertEquals(24_000, PcmFormat.parse("audio/pcm")!!.rate)
        assertEquals(24_000, PcmFormat.parse("audio/pcm; bits=16; channels=1")!!.rate)
    }

    @Test
    fun nonPcmOrUnsupportedFormatsAreRejected() {
        assertNull(PcmFormat.parse(null))
        assertNull(PcmFormat.parse("audio/wav"))
        assertNull(PcmFormat.parse("application/json"))
        assertNull(PcmFormat.parse("audio/pcm; encoding=float; bits=32"))
        assertFalse(PcmFormat.parse("audio/pcm; channels=2")!!.usable())
        assertFalse(PcmFormat.parse("audio/pcm; bits=8")!!.usable())
        assertFalse(PcmFormat.parse("audio/pcm; rate=1000")!!.usable())
        assertFalse(PcmFormat.parse("audio/pcm; rate=999999")!!.usable())
    }

    @Test
    fun theHeadCounterRunsPastOneBufferWithoutClipping() {
        // playbackHeadPosition is cumulative: it keeps counting past the buffer, so a 4-buffer sentence
        // must read as 4000 frames, not freeze at the buffer size.
        val head = HeadCounter()
        assertEquals(0L, head.advance(0))
        assertEquals(1_000L, head.advance(1_000))
        assertEquals(4_000L, head.advance(4_000))
        assertEquals(10_000L, head.advance(10_000))
    }

    @Test
    fun theHeadCounterUnwrapsTheUnsignedThirtyTwoBitWrap() {
        val head = HeadCounter()
        val before = 0xFFFF_FFFFL - 100L
        assertEquals(before, head.advance(before))
        // 100 frames later the platform counter runs off the end and comes back at 49.
        assertEquals(0xFFFF_FFFFL, head.advance(0xFFFF_FFFFL))
        assertEquals(0xFFFF_FFFFL + 50L, head.advance(49L))
    }

    @Test
    fun aFlushResetsTheHeadAndTheCountStartsOver() {
        val head = HeadCounter()
        head.advance(5_000)
        assertEquals(5_000L, head.frames)
        // flush(): the platform head goes back to 0 and the sink tells the counter.
        head.reset()
        assertEquals(0L, head.advance(0))
        assertEquals(320L, head.advance(320))
    }

    @Test
    fun theLevelIsZeroUntilAChunkHasActuallyStartedRendering() {
        val tracker = LevelTracker()
        tracker.onWritten(100, 0.8f)
        assertEquals("nothing rendered yet", 0f, tracker.levelAt(0), 0f)
        assertEquals("inside the chunk", 0.8f, tracker.levelAt(1), 0f)
        assertEquals("still inside", 0.8f, tracker.levelAt(99), 0f)
        assertEquals("the chunk finished, silence until the next one is written", 0f, tracker.levelAt(100), 0f)
    }

    @Test
    fun theLevelFollowsTheChunkUnderTheHead() {
        val tracker = LevelTracker()
        tracker.onWritten(100, 0.2f)
        tracker.onWritten(200, 0.9f)
        assertEquals(0.2f, tracker.levelAt(50), 0.0001f)
        assertEquals(0.9f, tracker.levelAt(150), 0.0001f)
        assertEquals(0f, tracker.levelAt(200), 0.0001f)
        assertEquals(0f, tracker.levelAt(9_999), 0.0001f)
    }

    @Test
    fun theLevelCurveMatchesTheRecorderSoBothWaveformsLookAlike() {
        assertEquals(0f, pcmLevel(ShortArray(32), 32), 0f)
        assertEquals(RecordingCap.level(ShortArray(32) { 1_000 }), pcmLevel(ShortArray(32) { 1_000 }, 32), 0.0001f)
        assertEquals(1f, pcmLevel(ShortArray(32) { Short.MAX_VALUE }, 32), 0.05f)
        assertEquals("count zero is silence, not a division", 0f, pcmLevel(ShortArray(4), 0), 0f)
    }

    @Test
    fun everyTerminalStateIsTerminal() {
        assertFalse(PlaybackState.Buffering.terminal())
        assertFalse(PlaybackState.Playing.terminal())
        assertTrue(PlaybackState.Done.terminal())
        assertTrue(PlaybackState.Stopped.terminal())
        assertTrue(PlaybackState.Failed(TtsErrorKind.Network).terminal())
    }

    @Test
    fun theEndpointAcceptsWhateverTheUserPasted() {
        for (raw in listOf(
            "https://api.deepseek.com",
            "https://api.deepseek.com/",
            "https://api.deepseek.com/v1",
            "https://api.deepseek.com/v1/",
            "https://api.deepseek.com/v1/tools/tts",
            "https://api.deepseek.com/tools/tts",
            "  https://api.deepseek.com  ",
        )) {
            assertEquals(raw, "https://api.deepseek.com/v1/tools/tts", TtsEndpoint.url(raw))
        }
        assertEquals("https://api.deepseek.com/v1/tools/tts", TtsEndpoint.url(null))
        assertEquals("https://api.deepseek.com/v1/tools/tts", TtsEndpoint.url(""))
    }

    @Test
    fun aCustomBaseKeepsItsOwnPath() {
        assertEquals("https://tts.example.com/v1/tools/tts", TtsEndpoint.url("https://tts.example.com"))
        assertEquals("http://10.0.2.2:8080/v1/tools/tts", TtsEndpoint.url("http://10.0.2.2:8080"))
    }

    @Test
    fun theSettingsRoundTripWithTheDocumentedDefaults() {
        val store = MemoryKeyValueStore()
        val settings = TtsSettings(store)
        assertEquals("stella", settings.voice)
        assertTrue("the fallback is on unless the user turns it off", settings.systemFallback)
        assertEquals("https://api.deepseek.com/v1/tools/tts", TtsEndpoint.url(settings.baseUrl))

        settings.voice = " tide "
        settings.systemFallback = false
        settings.baseUrl = "https://api.deepseek.com/v1/tools/tts"
        assertEquals("tide", settings.voice)
        assertFalse(settings.systemFallback)
        assertEquals("https://api.deepseek.com/v1/tools/tts", TtsEndpoint.url(settings.baseUrl))
    }

    @Test
    fun aBlankStoredVoiceFallsBackToStella() {
        val store = MemoryKeyValueStore(mapOf(TtsSettings.KEY_VOICE to "   "))
        assertEquals("stella", TtsSettings(store).voice)
    }

    @Test
    fun aGarbledFallbackFlagIsTreatedAsOn() {
        val store = MemoryKeyValueStore(mapOf(TtsSettings.KEY_FALLBACK to "maybe"))
        assertTrue(TtsSettings(store).systemFallback)
        store.put(TtsSettings.KEY_FALLBACK, "false")
        assertFalse(TtsSettings(store).systemFallback)
    }

    @Test
    fun theSharedVoiceSettingsFileIsTheRecorders() {
        assertEquals("pocket_agent_voice", VoiceSettings.PREFS)
    }
}
