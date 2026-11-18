package dev.pocketagent.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The frame/VAD layer, on synthetic audio only: configuration arithmetic, level scales, VAD
 * behaviour, and the segmenter's lengths (start, end, pre-roll, max).
 */
class VadAndUtteranceTest {

    private val config = DuplexConfig.DEFAULT

    @Test
    fun theConfigurationDerivesEveryCountFromFrameMs() {
        assertEquals(320, config.frameSamples)          // 20 ms at 16 kHz
        assertEquals(6, config.startFrames)             // 120 ms
        assertEquals(28, config.endSilenceFrames)       // 550 ms
        assertEquals(14, config.preRollFrames)          // 280 ms
        assertEquals(7, config.bargeFrames)             // 130 ms
        assertEquals(10, config.tailFrames)             // 200 ms
        assertEquals(4_480, config.preRollSamples)
    }

    @Test
    fun aDurationRoundsUpSoAThresholdCannotFireEarly() {
        // 130 ms at 20 ms frames is 6.5: rounding down would fire at 120 ms, which is a different rule.
        assertEquals(7, config.frames(130))
        assertEquals(0, config.frames(0))
        assertEquals(1, config.frames(1))
        assertEquals(28, config.frames(550))
    }

    @Test
    fun theConfigurationRefusesValuesThatWouldBreakTheAudioMath() {
        // A frame must be a whole number of samples: at 44.1 kHz, 7 ms is 308.7 samples.
        assertTrue(runCatching { DuplexConfig(sampleRate = 44_100, frameMs = 7) }.isFailure)
        assertTrue("16 kHz divides every allowed frameMs", runCatching { DuplexConfig(frameMs = 7) }.isSuccess)
        assertTrue(runCatching { DuplexConfig(frameMs = 3) }.isFailure)
        assertTrue(runCatching { DuplexConfig(frameMs = 41) }.isFailure)
        assertTrue(runCatching { DuplexConfig(energyFloor = -1f) }.isFailure)
        assertTrue(runCatching { DuplexConfig(tailBoost = 0.5f) }.isFailure)
        assertTrue("a longer cap than the service allows", runCatching { DuplexConfig(maxUtteranceMs = 130_000) }.isFailure)
    }

    @Test
    fun theTwoLevelScalesAreInversesWhereItMatters() {
        for (linear in listOf(0f, 0.001f, 0.01f, 0.04f, 0.09f)) {
            val display = FrameLevels.displayFromLinear(linear)
            val back = FrameLevels.linearFromPlayback(display)
            assertEquals("linear $linear", linear, back, 1e-6f)
        }
    }

    @Test
    fun aClampedPlaybackLevelConvertsToTheSmallestRmsThatCouldProduceIt() {
        assertEquals(0f, FrameLevels.linearFromPlayback(0f), 1e-6f)
        // 1.0 display is the clamp: any rms ≥ (1/1.4)² produced it, so the gate assumes the worst.
        assertEquals((1f / 1.4f) * (1f / 1.4f), FrameLevels.linearFromPlayback(1f), 1e-6f)
    }

    @Test
    fun theDisplayScaleIsTheSameCurveTheRecorderUses() {
        val pcm = AudioFixtures.speech(40, 0.2)
        assertEquals(RecordingCap.level(pcm), FrameLevels.display(pcm), 0f)
        // Same formula, prefix measured in place: identical but for the last float bit.
        assertEquals(
            "a prefix measures the same as the recorder would measure of that prefix",
            RecordingCap.level(pcm.copyOf(pcm.size / 2)),
            FrameLevels.display(pcm, pcm.size / 2),
            1e-6f,
        )
    }

    @Test
    fun theFixturesAreWhatTheirNamesClaim() {
        val room = AudioFixtures.rms(AudioFixtures.silence(200))
        val talk = AudioFixtures.rms(AudioFixtures.speech(200))
        assertEquals("a quiet room stays far below the floor: $room", true, room < 0.005f)
        assertTrue("voiced audio is well above it: $talk", talk > 0.05f)
        val both = AudioFixtures.rms(AudioFixtures.speechOverEcho(200))
        assertTrue("double talk is louder than the echo alone: $both", both > AudioFixtures.rms(AudioFixtures.echo(200)))
    }

    @Test
    fun theCommittedFixturesDecodeToTheLevelsTheRulesAssume() {
        // The same four sentences a device session replays; if a fixture changes, this is the test
        // that says whether the thresholds still describe it.
        val voiced = Wav.decode(AudioFixtures.resource("voiced-1s.wav"))
        val silence = Wav.decode(AudioFixtures.resource("silence-1s.wav"))
        val doubleTalk = Wav.decode(AudioFixtures.resource("doubletalk-1s.wav"))
        val echo = Wav.decode(AudioFixtures.resource("echo-1s.wav"))
        for (decoded in listOf(voiced, silence, doubleTalk, echo)) {
            assertEquals(16_000, decoded.rate)
            assertEquals(1, decoded.channels)
        }
        assertEquals(16_000, voiced.pcm.size)
        assertTrue("the voiced sample is speech", AudioFixtures.rms(voiced.pcm) > config.energyFloor * 3)
        assertTrue("the room sample is not", AudioFixtures.rms(silence.pcm) < config.energyFloor / 2)
        assertTrue(
            "double talk is louder than the echo it plays over",
            AudioFixtures.rms(doubleTalk.pcm) > AudioFixtures.rms(echo.pcm) * 1.5f,
        )
    }

    @Test
    fun theEnergyVadSaysNoToARoomAndYesToVoicedAudio() {
        val vad = EnergyVad()
        assertFalse(vad.isSpeech(AudioFixtures.silence(20), 0.0008f, config.energyFloor))
        assertTrue(vad.isSpeech(AudioFixtures.speech(20), 0.09f, config.energyFloor))
    }

    @Test
    fun theVadRespectsTheEchoAllowanceAboveTheFloor() {
        val vad = EnergyVad()
        val frame = AudioFixtures.speech(20)
        // The same frame is speech alone, and not speech when the cat is loud enough to explain it.
        assertTrue(vad.isSpeech(frame, 0.09f, 0.05f))
        assertFalse(vad.isSpeech(frame, 0.09f, 0.12f))
    }

    @Test
    fun theVadNeverTreatsTrueSilenceAsSpeech() {
        val vad = EnergyVad()
        assertFalse(vad.isSpeech(ShortArray(0), 0f, 0f))
        // Even with no echo and no floor configured, -60 dBFS noise is not speech.
        assertFalse(vad.isSpeech(AudioFixtures.silence(20), 0f, 0f))
    }

    @Test
    fun anUtteranceStartsWithTheExactPreRollAndEndsWhereThePauseBegins() {
        val segmenter = UtteranceSegmenter(config)
        val frame = config.frameSamples
        val preRoll = AudioFixtures.speech(config.preRollMs, 0.05)
        val voiced = AudioFixtures.speech(400)
        val pause = AudioFixtures.silence(config.endSilenceMs + 200)

        // 280 ms of audio first, then speech: the start fires 120 ms into it and keeps the pre-roll.
        for (each in AudioFixtures.framed(preRoll, frame)) segmenter.accept(each, each.size, false)
        var finished: UtteranceSegmenter.Utterance? = null
        for (each in AudioFixtures.framed(voiced, frame)) {
            finished = segmenter.accept(each, each.size, true) ?: finished
        }
        assertTrue("speech alone must not end a sentence", finished == null)

        for (each in AudioFixtures.framed(pause, frame)) {
            finished = segmenter.accept(each, each.size, false) ?: finished
            if (finished != null) break
        }
        val utterance = finished ?: throw AssertionError("the pause never ended the sentence")

        val spokenMs = utterance.pcm.size * 1000 / 16_000
        assertFalse(utterance.truncated)
        // The pre-roll window (280 ms) already holds the first 120 ms of speech, so the sentence is
        // 280 + (400 − 120) = 560 ms; the 550 ms pause is trimmed off, never uploaded.
        assertTrue("kept ${spokenMs}ms, expected about 560", spokenMs in 540..580)
    }

    @Test
    fun thePreRollRingHoldsExactlyTheConfiguredWindow() {
        val segmenter = UtteranceSegmenter(config)
        val frame = config.frameSamples
        // Feed more than the window: the ring must keep the newest preRollSamples, oldest first.
        val samples = ShortArray(config.preRollSamples * 2) { (it % 30_000).toShort() }
        for (each in AudioFixtures.framed(samples, frame)) segmenter.accept(each, each.size, false)
        val kept = segmenter.preRoll()
        assertEquals(config.preRollSamples, kept.size)
        assertEquals("the window is the tail of what arrived", samples.takeLast(kept.size), kept.toList())
    }

    @Test
    fun theStartRequiresTheWholeStartWindow() {
        val segmenter = UtteranceSegmenter(config)
        val one = ShortArray(config.frameSamples) { 4_000 }
        repeat(config.startFrames - 1) {
            assertNull(segmenter.accept(one, one.size, true))
            assertFalse("still counting", segmenter.active)
        }
        assertNull(segmenter.accept(one, one.size, true))
        assertTrue("the last frame of the window starts it", segmenter.active)
    }

    @Test
    fun aShortGapInsideASentenceIsKeptNotCut() {
        val segmenter = UtteranceSegmenter(config)
        val frame = config.frameSamples
        val words = AudioFixtures.framed(AudioFixtures.speech(120), frame)
        for (each in words) segmenter.accept(each, each.size, true)
        // A 200 ms hesitation — under the 550 ms end rule.
        val gap = AudioFixtures.framed(AudioFixtures.silence(180), frame)
        for (each in gap) assertNull(segmenter.accept(each, each.size, false))
        assertTrue("a hesitation must not end the sentence", segmenter.active)
        val more = AudioFixtures.framed(AudioFixtures.speech(120), frame)
        var finished: UtteranceSegmenter.Utterance? = null
        for (each in more) finished = segmenter.accept(each, each.size, true) ?: finished
        assertNull(finished)
    }

    @Test
    fun theMaxUtteranceCutsAndSaysSo() {
        val short = DuplexConfig(maxUtteranceMs = 400)
        val segmenter = UtteranceSegmenter(short)
        val frame = short.frameSamples
        var finished: UtteranceSegmenter.Utterance? = null
        repeat(40) {
            val each = ShortArray(frame) { 4_000 }
            finished = segmenter.accept(each, each.size, true) ?: finished
        }
        val utterance = finished ?: throw AssertionError("the cap never fired")
        assertTrue(utterance.truncated)
        assertTrue(utterance.pcm.size <= short.maxUtteranceSamples + frame)
    }

    @Test
    fun flushingReturnsWhatWasCollectingAndResettingDropsIt() {
        val segmenter = UtteranceSegmenter(config)
        val frame = config.frameSamples
        repeat(30) { segmenter.accept(ShortArray(frame) { 3_000 }, frame, true) }
        assertTrue(segmenter.active)
        val flushed = segmenter.flush() ?: throw AssertionError("nothing was collected")
        assertTrue(flushed.pcm.isNotEmpty())
        assertFalse(segmenter.active)

        repeat(30) { segmenter.accept(ShortArray(frame) { 3_000 }, frame, true) }
        segmenter.reset()
        assertFalse(segmenter.active)
        assertNull(segmenter.flush())
        assertEquals(0, segmenter.collectedSamples)
    }

}
