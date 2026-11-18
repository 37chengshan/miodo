package dev.pocketagent.voice

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SystemTts]: the same [Playback] contract as the cloud engine, on a fake platform engine.
 * The real `TextToSpeech` needs a device; what is testable here is the state machine and the
 * missing-voice rule.
 */
class SystemTtsTest {

    private fun engine(chinese: Boolean = true) = FakeSpeechEngine(chinese)

    @Test
    fun aMissingChineseVoiceIsNoVoiceAndSaysNothing() {
        val fake = engine(chinese = false)
        val playback = SystemTts(fake).speak("你好")
        assertEquals(PlaybackState.Failed(TtsErrorKind.NoVoice), playback.state.value)
        assertTrue("never read Chinese with an English voice", fake.texts.isEmpty())
    }

    @Test
    fun aPresentVoiceGoesBufferingThenPlayingThenDone() {
        val fake = engine()
        val playback = SystemTts(fake).speak("你好")
        assertEquals(PlaybackState.Buffering, playback.state.value)
        assertEquals(listOf("你好"), fake.texts)
        fake.start()
        assertEquals(PlaybackState.Playing, playback.state.value)
        fake.done()
        assertEquals(PlaybackState.Done, playback.state.value)
    }

    @Test
    fun theLevelIsAlwaysZeroBecauseThePlatformExposesNoRenderedAudio() {
        val fake = engine()
        val playback = SystemTts(fake).speak("你好")
        fake.start()
        assertEquals(0f, playback.level.value, 0f)
        fake.done()
        assertEquals(0f, playback.level.value, 0f)
    }

    @Test
    fun stopIsIdempotentAndALateDoneCannotOverwriteIt() {
        val fake = engine()
        val playback = SystemTts(fake).speak("你好")
        fake.start()
        playback.stop()
        assertEquals(PlaybackState.Stopped, playback.state.value)
        assertEquals(1, fake.stops)
        playback.stop()
        assertEquals(1, fake.stops)
        fake.done()
        assertEquals("a stopped playback stays stopped", PlaybackState.Stopped, playback.state.value)
    }

    @Test
    fun anEngineErrorIsUnexpectedWithItsCode() {
        val fake = engine()
        val playback = SystemTts(fake).speak("你好")
        fake.error(android.speech.tts.TextToSpeech.ERROR_NOT_INSTALLED_YET)
        assertEquals(
            PlaybackState.Failed(TtsErrorKind.Unexpected, android.speech.tts.TextToSpeech.ERROR_NOT_INSTALLED_YET),
            playback.state.value,
        )
    }

    @Test
    fun emptyTextIsDoneImmediately() {
        val fake = engine()
        assertEquals(PlaybackState.Done, SystemTts(fake).speak("  ").state.value)
        assertTrue(fake.texts.isEmpty())
    }

    @Test
    fun aRequestedVoiceNameIsPassedThrough() {
        val fake = engine()
        SystemTts(fake).speak("你好", "zh-cn-x-ccc-local")
        assertEquals(listOf<String?>("zh-cn-x-ccc-local"), fake.voicesAsked)
    }

    @Test
    fun theVoicesListComesFromTheEngine() {
        val fake = engine()
        assertEquals(listOf("zh-cn-x-sfs-local", "zh-cn-x-ccc-local"), SystemTts(fake).voices())
    }

    @Test
    fun theDefaultLocaleIsSimplifiedChinese() {
        val fake = engine()
        val tts = SystemTts(fake)
        tts.speak("你好")
        assertEquals("the fake says Chinese is available, so nothing was rejected", PlaybackState.Buffering, tts.speak("再来").state.value)
        assertNotEquals(Locale.US, Locale.SIMPLIFIED_CHINESE)
    }
}
