package dev.pocketagent.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The barge-in rules, the only part of the duplex path where a wrong answer is audible: too eager and
 * the cat interrupts itself, too slow and the user has to shout twice.
 *
 * Every case is synthetic PCM with a known RMS, so each assertion names the level it compared.
 */
class BargeInTest {

    private val config = DuplexConfig.DEFAULT

    private fun gate() = BargeInGate(config)

    /** One frame of the fixture at the given amplitude, as the gate would see it. */
    private fun frame(amplitude: Double): ShortArray = AudioFixtures.speech(config.frameMs, amplitude)

    @Test
    fun aQuietRoomIsNotATrigger() {
        val decision = gate().decide(AudioFixtures.silence(config.frameMs))
        assertFalse("room noise is below the floor: ${decision.local} vs ${decision.threshold}", decision.isSpeech)
        assertEquals(config.energyFloor, decision.threshold, 1e-6f)
    }

    @Test
    fun theCatsOwnVoiceReturningDoesNotTrigger() {
        // The far end at a loud display level; the microphone hears that same audio scaled down.
        val playbackLevel = FrameLevels.displayFromLinear(0.09f)
        val heard = frame(0.09 * 0.4)          // room gain well below the echo allowance
        val decision = gate().decide(heard, heard.size, playbackLevel)
        assertFalse(
            "echo at ${decision.local} must stay under ${decision.threshold}",
            decision.isSpeech,
        )
    }

    @Test
    fun ttsOnlyNeverTriggersOverAWholeSentence() {
        // A 3 s sentence: the far end louder than the room, the mic hearing only that echo.
        val playbackLevel = FrameLevels.displayFromLinear(0.12f)
        val heard = frame(0.12 * 0.5)
        var speech = 0
        repeat(150) {
            if (gate().decide(heard, heard.size, playbackLevel).isSpeech) speech++
        }
        assertEquals("echo explained every frame", 0, speech)
    }

    @Test
    fun doubleTalkDoesTriggerAndKeepsTheFirstSyllable() {
        val detector = BargeInDetector(config)
        val playbackLevel = FrameLevels.displayFromLinear(0.08f)
        val preRoll = AudioFixtures.speech(config.preRollMs, 0.1)

        // The user starts talking *while* the cat does: near-end on top of the far end.
        val both = AudioFixtures.speechOverEcho(config.frameMs * (config.bargeFrames + 2), near = 0.4, far = 0.08)
        var action: BargeInDetector.Action = BargeInDetector.Action.Ignore
        var frames = 0
        for (each in AudioFixtures.framed(both, config.frameSamples)) {
            frames++
            action = detector.observe(each, each.size, playbackLevel, preRoll)
            if (action is BargeInDetector.Action.StopPlayback) break
        }
        val fired = action as? BargeInDetector.Action.StopPlayback
            ?: throw AssertionError("double talk never barged in after $frames frames")

        // It fires on the frame that completes bargeMs, not later: 130 ms = 7 frames.
        assertEquals(config.bargeFrames, frames)
        assertTrue("the trigger level is the near-end level: ${fired.triggerLevel}", fired.triggerLevel > 0.1f)
        assertFalse("the pre-roll must carry audio, or the first syllable is lost", fired.preRoll.isEmpty())
        assertTrue("the pre-roll is the configured length", fired.preRoll.size >= config.preRollSamples)
    }

    @Test
    fun thePreRollHoldsTheAudioBeforeTheTrigger() {
        val detector = BargeInDetector(config)
        // Distinct amplitudes per frame, so the kept audio can be identified by its content, not size.
        val preRollFrames = (1..config.preRollFrames).map { frame(0.02 * it) }
        val preRoll = preRollFrames.reduce { acc, next -> acc + next }
        val loud = AudioFixtures.speechOverEcho(config.frameMs * config.bargeFrames, near = 0.4, far = 0.0)

        var fired: BargeInDetector.Action.StopPlayback? = null
        for (each in AudioFixtures.framed(loud, config.frameSamples)) {
            val action = detector.observe(each, each.size, 0f, preRoll)
            if (action is BargeInDetector.Action.StopPlayback) {
                fired = action
                break
            }
        }
        val kept = fired ?: throw AssertionError("no barge-in")
        assertEquals(
            "the pre-roll is exactly the audio handed in",
            preRoll.toList(),
            kept.preRoll.toList(),
        )
    }

    @Test
    fun theKeptPreRollCoversTheWholeConfiguredWindow() {
        val detector = BargeInDetector(config)
        // A distinct amplitude per frame: each 20 ms block is identifiable in the kept audio.
        val frames = (1..config.preRollFrames).map { frame(0.01 * it) }
        val preRoll = frames.reduce { acc, next -> acc + next }
        assertEquals(config.preRollSamples, preRoll.size)

        val loud = AudioFixtures.speechOverEcho(config.frameMs * config.bargeFrames, near = 0.4, far = 0.0)
        var fired: BargeInDetector.Action.StopPlayback? = null
        for (each in AudioFixtures.framed(loud, config.frameSamples)) {
            val action = detector.observe(each, each.size, 0f, preRoll)
            if (action is BargeInDetector.Action.StopPlayback) {
                fired = action
                break
            }
        }
        val kept = fired ?: throw AssertionError("no barge-in")
        assertEquals(
            "the pre-roll must be the full configured window, or the first syllable is lost",
            config.preRollSamples,
            kept.preRoll.size,
        )
        assertEquals("and it must be the audio that came in", preRoll.toList(), kept.preRoll.toList())
    }

    @Test
    fun aShortNoiseBurstDoesNotBargeIn() {
        val detector = BargeInDetector(config)
        val loud = AudioFixtures.speechOverEcho(config.frameMs * (config.bargeFrames - 1), near = 0.4, far = 0.0)
        var fired = false
        for (each in AudioFixtures.framed(loud, config.frameSamples)) {
            if (detector.observe(each, each.size, 0f, ShortArray(0)) is BargeInDetector.Action.StopPlayback) fired = true
        }
        // One frame short of bargeMs, then silence: the counter must reset, not carry over.
        repeat(3) {
            val quiet = AudioFixtures.silence(config.frameMs)
            if (detector.observe(quiet, quiet.size, 0f, ShortArray(0)) is BargeInDetector.Action.StopPlayback) fired = true
        }
        assertFalse("a burst shorter than bargeMs is a cough, not a barge-in", fired)
        assertEquals(0, detector.progress)
    }

    @Test
    fun theTriggerFiresExactlyOncePerSentence() {
        val detector = BargeInDetector(config)
        val loud = AudioFixtures.speechOverEcho(config.frameMs * 40, near = 0.45, far = 0.0)
        var triggers = 0
        for (each in AudioFixtures.framed(loud, config.frameSamples)) {
            if (detector.observe(each, each.size, 0f, ShortArray(0)) is BargeInDetector.Action.StopPlayback) triggers++
        }
        assertEquals("a barge-in is one event, not a stream", 1, triggers)
        assertTrue(detector.triggered)
        detector.reset()
        assertFalse(detector.triggered)
    }

    @Test
    fun theTailWindowRaisesTheEchoBarWithoutRaisingTheFloor() {
        val gate = gate()
        // The tail matters only while echo is still in the room: a decaying far end, not silence.
        // Linear: far end 0.0106 → 0.0159 mid-sentence (still under the fixture's 0.0193 rms, so the
        // gate hears the user), ×2 in the tail → 0.0318 (above it, so it reads as residual echo).
        val decaying = FrameLevels.displayFromLinear(0.0106f)
        val heard = frame(0.04)
        val normal = gate.decide(heard, heard.size, decaying, BargeInGate.TailState.None)
        val settling = gate.decide(heard, heard.size, decaying, BargeInGate.TailState.Settling)
        assertTrue("mid-sentence that frame is a barge-in: ${normal.threshold} vs ${normal.local}", normal.isSpeech)
        assertFalse("in the tail it can still be residual echo: ${settling.threshold} vs ${settling.local}", settling.isSpeech)
        // With the speaker silent the tail must change nothing, or it would eat the first word.
        val silentSettling = gate.decide(heard, heard.size, 0f, BargeInGate.TailState.Settling)
        assertEquals(config.energyFloor, silentSettling.threshold, 1e-6f)
        assertTrue("a real first syllable after a sentence is never eaten", silentSettling.isSpeech)
    }

    @Test
    fun aLoudCatMakesTheGateStricter() {
        val quiet = gate().decide(frame(0.08), config.frameSamples, playbackLevel = 0f)
        val loudPlayback = FrameLevels.displayFromLinear(0.16f)
        val loud = gate().decide(frame(0.08), config.frameSamples, playbackLevel = loudPlayback)
        assertTrue(quiet.isSpeech)
        assertFalse("the same frame is echo when the cat is at 0.16: ${loud.threshold}", loud.isSpeech)
        assertTrue(loud.threshold > quiet.threshold)
    }

    @Test
    fun theDefaultEchoFactorAssumesWorseThanUnityGain() {
        assertTrue("a room can return more than we played", config.echoFactor >= 1f)
        assertTrue("the tail is stricter than the sentence", config.tailBoost > 1f)
        assertEquals(1.5f, config.echoFactor, 1e-6f)
        assertEquals(2.0f, config.tailBoost, 1e-6f)
    }

    @Test
    fun aPlaybackLevelIsTheFarEndReferenceAndNotTheRoom() {
        // At a loud playback level, an echo-only frame at half that level stays under the allowance.
        val playbackLevel = FrameLevels.displayFromLinear(0.2f)
        val half = gate().decide(frame(0.1), config.frameSamples, playbackLevel)
        assertFalse(half.isSpeech)
        // The same frame with the speaker silent is plainly speech.
        assertTrue(gate().decide(frame(0.1), config.frameSamples, 0f).isSpeech)
        assertNotEquals(half.threshold, 0f)
    }

    @Test
    fun defaultHangoverWindowIs200Ms() {
        assertEquals(200, BargeInDetector.DEFAULT_HANGOVER_MS)
    }

    @Test
    fun reverbWithin200msHangoverDoesNotSelfTriggerBargeIn() {
        val detector = BargeInDetector(config)
        val loudPlayback = FrameLevels.displayFromLinear(0.12f)
        val reverbFrame = frame(0.06) // above energyFloor (0.015), below echo allowance of 0.12 * 1.5
        val preRoll = AudioFixtures.speech(config.preRollMs, 0.05)

        // Play at loud level for 2 frames, then playback level drops abruptly to 0 (TTS pause/tail).
        repeat(2) {
            assertEquals(
                BargeInDetector.Action.Ignore,
                detector.observe(reverbFrame, reverbFrame.size, loudPlayback, preRoll),
            )
        }
        // 10 frames = 200 ms hangover window: reverb must still be suppressed throughout.
        val hangoverFrames = config.frames(BargeInDetector.DEFAULT_HANGOVER_MS)
        assertTrue("hangover should cover >= bargeFrames to suppress tail echo", hangoverFrames >= config.bargeFrames)
        repeat(hangoverFrames) { index ->
            val action = detector.observe(reverbFrame, reverbFrame.size, 0f, preRoll)
            assertEquals("reverb frame #$index inside 200ms hangover must not trigger", BargeInDetector.Action.Ignore, action)
        }
        assertFalse(detector.triggered)
    }

    @Test
    fun speechAfter200msHangoverExpiresTriggersBargeIn() {
        val detector = BargeInDetector(config)
        val loudPlayback = FrameLevels.displayFromLinear(0.12f)
        val userSpeech = frame(0.06)
        val preRoll = AudioFixtures.speech(config.preRollMs, 0.05)

        detector.observe(AudioFixtures.silence(config.frameMs), config.frameSamples, loudPlayback, preRoll)
        // Wait out the 200 ms hangover window with silence.
        repeat(config.frames(BargeInDetector.DEFAULT_HANGOVER_MS)) {
            detector.observe(AudioFixtures.silence(config.frameMs), config.frameSamples, 0f, preRoll)
        }
        // Now real user speech at 0.06 (above energyFloor 0.015) triggers barge-in cleanly.
        var fired: BargeInDetector.Action.StopPlayback? = null
        repeat(config.bargeFrames) {
            val action = detector.observe(userSpeech, userSpeech.size, 0f, preRoll)
            if (action is BargeInDetector.Action.StopPlayback) fired = action
        }
        assertTrue("user speech after 200ms hangover must barge in", fired != null)
    }
}
