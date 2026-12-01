package dev.pocketagent.voice

import android.media.AudioAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F14 unit tests for [AudioTrackSink] and [SystemTts] call-mode (`forCall`) audio attributes.
 */
class TtsInputCallModeTest {

    @Test
    fun audioTrackSinkUsesVoiceCommunicationUsageWhenForCallIsTrue() {
        val assistant = AudioTrackSink(24_000)
        assertFalse(assistant.forCall)
        assertEquals(AudioAttributes.USAGE_ASSISTANT, assistant.effectiveUsage)
        assertEquals(AudioTrackSink.DEFAULT_BUFFER_MULTIPLIER, assistant.effectiveBufferMultiplier)

        val call = AudioTrackSink(24_000, forCall = true)
        assertTrue(call.forCall)
        assertEquals(AudioAttributes.USAGE_VOICE_COMMUNICATION, call.effectiveUsage)
        assertEquals(AudioTrackSink.CALL_BUFFER_MULTIPLIER, call.effectiveBufferMultiplier)
    }

    @Test
    fun audioTrackSinkFactoryPropagatesForCallFlag() {
        val defaultSink = AudioTrackSink.factory().create(24_000) as AudioTrackSink
        assertFalse(defaultSink.forCall)
        assertEquals(AudioAttributes.USAGE_ASSISTANT, defaultSink.effectiveUsage)

        val callSink = AudioTrackSink.factory(forCall = true).create(24_000) as AudioTrackSink
        assertTrue(callSink.forCall)
        assertEquals(AudioAttributes.USAGE_VOICE_COMMUNICATION, callSink.effectiveUsage)
        assertEquals(AudioTrackSink.CALL_BUFFER_MULTIPLIER, callSink.effectiveBufferMultiplier)
    }

    @Test
    fun systemTtsForwardsForCallToPlatformEngine() {
        val recorded = ArrayList<Boolean>()
        val fake = object : SystemSpeechEngine {
            override fun isLanguageAvailable(locale: java.util.Locale) = true
            override fun selectLanguage(locale: java.util.Locale) = true
            override fun maxInputLength() = 4_000
            override fun voices() = emptyList<String>()
            override fun speak(
                text: String,
                voice: String?,
                onStart: () -> Unit,
                onDone: () -> Unit,
                onError: (Int) -> Unit,
            ) = Unit
            override fun setForCall(forCall: Boolean) {
                recorded += forCall
            }
            override fun stop() = Unit
            override fun shutdown() = Unit
        }
        val tts = SystemTts(fake)
        tts.setForCall(true)
        tts.setForCall(false)
        assertEquals(listOf(true, false), recorded)
    }
}
