package dev.pocketagent.voice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The parts of recording a JVM can check: the 120 s cap, the waveform level, and the debug
 * WAV-file recorder end to end (decode, resample, stop/cancel). AudioRecord itself needs a device.
 */
class RecorderTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun theCapIsOneHundredTwentySecondsOfSamples() {
        assertEquals(1_920_000, AsrLimits.MAX_SAMPLES)
        assertFalse(RecordingCap.reached(AsrLimits.MAX_SAMPLES - 1))
        assertTrue(RecordingCap.reached(AsrLimits.MAX_SAMPLES))
        assertTrue(RecordingCap.reached(AsrLimits.MAX_SAMPLES + 1))
    }

    @Test
    fun silenceIsZeroAndFullScaleTouchesOne() {
        assertEquals(0f, RecordingCap.level(ShortArray(256)), 0.0001f)
        assertEquals(1f, RecordingCap.level(ShortArray(256) { Short.MAX_VALUE }), 0.05f)
        val quiet = RecordingCap.level(ShortArray(256) { 300 })
        assertTrue("quiet speech still moves the bar: $quiet", quiet > 0f && quiet < 0.5f)
        assertEquals(0f, RecordingCap.level(ShortArray(0)), 0f)
    }

    @Test
    fun smoothingKeepsTheBarFromFlickering() {
        assertEquals(0.6f, RecordingCap.smooth(1f, 0f), 0.0001f)
        assertEquals(0.4f, RecordingCap.smooth(0f, 1f), 0.0001f)
        assertEquals(0.5f, RecordingCap.smooth(0.5f, 0.5f), 0.0001f)
    }

    @Test
    fun aWavFileIsPlayedBackThroughTheSameRecorderContract() {
        val pcm = ShortArray(Wav.RATE / 2) { (it % 200 - 100).toShort() }
        val file = temp.newFile("zh.wav").apply { writeBytes(Wav.encode(pcm)) }
        val recorder = WavFileRecorder(file)

        assertTrue(recorder.start())
        val captured = recorder.stop()

        assertArrayEquals(pcm, captured)
        assertFalse(recorder.recording.value)
        assertTrue(recorder.elapsedMs.value > 0)
        assertFalse("a 0.5 s clip is far under the cap", recorder.autoStopped.value)
    }

    @Test
    fun aFileAtAnotherRateIsResampledToSixteenK() {
        val at8k = ShortArray(4_000) { 1000 }
        val file = temp.newFile("en.wav").apply { writeBytes(Wav.encode(at8k, rate = 8_000)) }
        val captured = WavFileRecorder(file).let {
            it.start()
            it.stop()
        }
        assertEquals(8_000, captured.size)
    }

    @Test
    fun aClipLongerThanTheCapIsCutAndReported() {
        val tooLong = ShortArray(AsrLimits.MAX_SAMPLES + 16_000)
        val file = temp.newFile("long.wav").apply { writeBytes(Wav.encode(tooLong)) }
        val recorder = WavFileRecorder(file)

        recorder.start()
        val captured = recorder.stop()

        assertEquals(AsrLimits.MAX_SAMPLES, captured.size)
        assertTrue("the bar should say the cap ended it", recorder.autoStopped.value)
    }

    @Test
    fun cancelDiscardsTheRecording() {
        val file = temp.newFile("c.wav").apply { writeBytes(Wav.encode(ShortArray(1_600) { 5 })) }
        val recorder = WavFileRecorder(file)
        recorder.start()
        recorder.cancel()
        assertEquals(0, recorder.stop().size)
        assertEquals(0f, recorder.level.value, 0f)
        assertFalse(recorder.recording.value)
    }

    @Test
    fun aBadFileFailsToStartInsteadOfCrashing() {
        val notWav = temp.newFile("bad.wav").apply { writeText("not a wav file") }
        assertFalse(WavFileRecorder(notWav).start())
        val missing = File(temp.root, "missing.wav")
        assertFalse(WavFileRecorder(missing).start())
    }

    @Test
    fun theFactoryUsesTheDebugFileWhenTheHookIsSet() {
        val file = temp.newFile("hook.wav").apply { writeBytes(Wav.encode(ShortArray(800) { 1 })) }
        VoiceTestHook.wavPath = file.absolutePath
        try {
            val recorder = Recorders.create()
            assertTrue("the hook must win over the microphone", recorder is WavFileRecorder)
            assertTrue(recorder.start())
            assertEquals(800, recorder.stop().size)
        } finally {
            VoiceTestHook.wavPath = null
        }
    }
}
