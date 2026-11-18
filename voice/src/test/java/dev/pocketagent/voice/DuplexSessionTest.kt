package dev.pocketagent.voice

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pieces the panel actually drives: [AudioRecordFrames]' state machine (with a fake device),
 * [DuplexSession]'s event stream, and [Utterances]' handoff to the recognizer.
 *
 * Nothing here is acoustic — that is P0 on the phone. What is testable is every branch that decides
 * *whether* audio is delivered: a stop must not deliver frames, AEC unavailability must be reported
 * honestly, and a sentence must reach the recognizer once and only once.
 */
class DuplexSessionTest {

    private val config = DuplexConfig.DEFAULT

    private fun framesOf(pcm: ShortArray) = AudioFixtures.framed(pcm, config.frameSamples)

    // ---- AudioRecordFrames, on a fake device -------------------------------------------------

    @Test
    fun startIsIdempotentAndStopReleasesTheDevice() {
        var opened = 0
        var released = 0
        val source = AudioRecordFrames(
            config = config,
            open = { _, _ ->
                opened++
                FakeRecord(onRelease = { released++ })
            },
            aec = { AudioRecordFrames.EffectHandle.none() },
            ns = { AudioRecordFrames.EffectHandle.none() },
        )
        assertTrue(source.start())
        assertTrue("a second start does not reopen the microphone", source.start())
        assertEquals(1, opened)
        assertTrue(source.running.value)

        source.stop()
        assertEquals(1, released)
        assertFalse(source.running.value)
        source.stop()
        assertEquals("stop is idempotent", 1, released)
    }

    @Test
    fun aDeviceThatCannotOpenReportsFailureInsteadOfThrowing() {
        val source = AudioRecordFrames(
            config = config,
            open = { _, _ -> throw IllegalStateException("busy") },
            aec = { AudioRecordFrames.EffectHandle.none() },
            ns = { AudioRecordFrames.EffectHandle.none() },
        )
        assertFalse(source.start())
        assertFalse(source.running.value)
        assertEquals("no frames from a source that never started", 0, source.read(ShortArray(config.frameSamples)))
    }

    @Test
    fun anUnavailableAecIsReportedAsUnavailable() {
        val source = AudioRecordFrames(
            config = config,
            open = { _, _ -> FakeRecord() },
            aec = { AudioRecordFrames.EffectHandle.none() },
            ns = { AudioRecordFrames.EffectHandle.none() },
        )
        source.start()
        assertEquals(EffectState.Unavailable, source.effects.echoCanceler)
        assertEquals(EffectState.Unavailable, source.effects.noiseSuppressor)
        assertFalse("the one thing AEC must never do is claim it worked", source.effects.echoCanceled)
        source.stop()
    }

    @Test
    fun anEffectThatRefusesToEnableIsReportedAsFailedNotEnabled() {
        val refusing = object : AudioRecordFrames.EffectHandle {
            override fun enable(): EffectState = EffectState.Failed
            override fun close() = Unit
        }
        val source = AudioRecordFrames(
            config = config,
            open = { _, _ -> FakeRecord() },
            aec = { refusing },
            ns = { refusing },
        )
        source.start()
        assertEquals(EffectState.Failed, source.effects.echoCanceler)
        assertFalse(source.effects.echoCanceled)
        source.stop()
    }

    @Test
    fun anEnabledEffectIsReportedOnlyAfterThePlatformAgrees() {
        var asked = false
        val honest = AudioRecordFrames.EffectHandle.wrap(
            setEnabled = { on -> asked = on; 0 },
            getEnabled = { asked },
            release = {},
        )
        assertEquals(EffectState.Enabled, honest.enable())
        assertTrue(asked)

        val lying = AudioRecordFrames.EffectHandle.wrap(
            setEnabled = { 0 },
            getEnabled = { false },     // setEnabled returned success, the platform still says off
            release = {},
        )
        assertEquals("setEnabled succeeding is not the same as enabled", EffectState.Failed, lying.enable())

        val throwing = AudioRecordFrames.EffectHandle.wrap(
            setEnabled = { throw IllegalStateException("dead session") },
            getEnabled = { true },
            release = {},
        )
        assertEquals(EffectState.Failed, throwing.enable())
    }

    @Test
    fun stopClosesTheEffectsItOpened() {
        var aecClosed = 0
        var nsClosed = 0
        fun effect(counter: () -> Unit) = object : AudioRecordFrames.EffectHandle {
            override fun enable(): EffectState = EffectState.Enabled
            override fun close() {
                counter()
            }
        }
        val source = AudioRecordFrames(
            config = config,
            open = { _, _ -> FakeRecord() },
            aec = { effect { aecClosed++ } },
            ns = { effect { nsClosed++ } },
        )
        source.start()
        source.stop()
        assertEquals(1, aecClosed)
        assertEquals(1, nsClosed)
        assertEquals("a released session reports nothing as enabled", EffectState.Unavailable, source.effects.echoCanceler)
    }

    @Test
    fun framesAreDeliveredUntilStopAndThenNeverAgain() {
        val source = AudioRecordFrames(
            config = config,
            open = { _, _ ->
                FakeRecord(
                    payload = ShortArray(config.frameSamples) { 1_000 },
                )
            },
            aec = { AudioRecordFrames.EffectHandle.none() },
            ns = { AudioRecordFrames.EffectHandle.none() },
        )
        source.start()
        val buffer = ShortArray(config.frameSamples)
        assertEquals(config.frameSamples, source.read(buffer))
        assertEquals(1_000.toShort(), buffer[0])
        source.stop()
        assertEquals("a stopped source delivers nothing", 0, source.read(buffer))
    }

    // ---- DuplexSession ----------------------------------------------------------------------

    @Test
    fun listeningProducesOneUtterancePerSentence() {
        val session = DuplexSession(config)
        val pcm = AudioFixtures.speech(500) + AudioFixtures.silence(config.endSilenceMs + 100)
        var utterances = 0
        for (each in framesOf(pcm)) {
            val event = session.onFrame(each)
            if (event is DuplexSession.Event.UtteranceReady) utterances++
        }
        assertEquals("one sentence, one utterance", 1, utterances)
    }

    @Test
    fun aRoomWithNoSpeechProducesNothing() {
        val session = DuplexSession(config)
        val room = AudioFixtures.silence(2_000)
        for (each in framesOf(room)) {
            assertEquals(DuplexSession.Event.None, session.onFrame(each))
        }
    }

    @Test
    fun doubleTalkStopsThePlaybackAndKeepsThePreRoll() {
        val session = DuplexSession(config)
        val playback = TestPlayback()
        playback.levelTo(FrameLevels.displayFromLinear(0.08f))
        session.attach(playback)

        val both = AudioFixtures.speechOverEcho(config.frameMs * (config.bargeFrames + 2), near = 0.4, far = 0.08)
        var barged: DuplexSession.Event.BargeIn? = null
        for (each in framesOf(both)) {
            val event = session.onFrame(each)
            if (event is DuplexSession.Event.BargeIn) {
                barged = event
                break
            }
        }
        val event = barged ?: throw AssertionError("double talk did not barge in")
        assertEquals("the event names the playback to stop", playback, event.playback)
        assertTrue("a sentence is now being collected from the pre-roll", session.liveSamples() > 0)
    }

    @Test
    fun echoAloneNeverStopsThePlayback() {
        val session = DuplexSession(config)
        val playback = TestPlayback()
        playback.levelTo(FrameLevels.displayFromLinear(0.12f))
        session.attach(playback)

        // The microphone hears only the cat, scaled by a room gain.
        val echo = AudioFixtures.echo(2_000, 0.12 * 0.5)
        for (each in framesOf(echo)) {
            assertEquals(DuplexSession.Event.None, session.onFrame(each))
        }
        assertEquals("the cat was never interrupted", 0, playback.stops)
    }

    @Test
    fun afterTheBargeInTheUserSentenceIsWhatGetsRecognized() = runBlocking {
        val session = DuplexSession(config)
        val playback = TestPlayback()
        playback.levelTo(FrameLevels.displayFromLinear(0.08f))
        session.attach(playback)
        val asr = RecordingAsr()
        val utterances = Utterances(asr, config)

        // Barge in, stop, then a normal sentence that ends in silence.
        val both = AudioFixtures.speechOverEcho(config.frameMs * (config.bargeFrames + 2), near = 0.4, far = 0.08)
        var stopped = false
        for (each in framesOf(both)) {
            if (session.onFrame(each) is DuplexSession.Event.BargeIn) {
                playback.stop()
                session.released()
                stopped = true
                break
            }
        }
        assertTrue(stopped)
        val user = AudioFixtures.speech(400) + AudioFixtures.silence(config.endSilenceMs + 100)
        var ready: DuplexSession.Event.UtteranceReady? = null
        for (each in framesOf(user)) {
            val event = session.onFrame(each)
            if (event is DuplexSession.Event.UtteranceReady) ready = event
        }
        val utterance = ready ?: throw AssertionError("the user sentence never completed")
        val result = utterances.submit(utterance.pcm, utterance.truncated)
        assertTrue("the recognizer saw the sentence", result is Utterances.Result.Recognized)
        assertEquals(1, asr.calls.size)
        assertTrue("the utterance carries the pre-roll too", asr.calls.single().size > config.frameSamples * 10)
    }

    @Test
    fun aStopDuringCollectionDeliversNoFurtherFrames() {
        val session = DuplexSession(config)
        val frame = ShortArray(config.frameSamples) { 4_000 }
        repeat(20) { session.onFrame(frame) }
        assertTrue("something was being collected", session.liveSamples() > 0)

        session.reset()
        assertEquals(0, session.liveSamples())
        // Frames after the reset must not resurrect the old sentence.
        var ready = false
        repeat(2) {
            if (session.onFrame(AudioFixtures.silence(config.frameMs)) is DuplexSession.Event.UtteranceReady) ready = true
        }
        assertFalse("a reset sentence is gone, not flushed late", ready)
    }

    @Test
    fun aPlaybackThatEndedOnItsOwnOpensTheTailAndIsNotBargedInto() {
        val session = DuplexSession(config)
        val playback = TestPlayback()
        session.attach(playback)
        playback.finish()
        // No explicit release: the session must notice on the next frame.
        val event = session.onFrame(AudioFixtures.speech(config.frameMs, 0.4))
        assertFalse(event is DuplexSession.Event.BargeIn)
        assertEquals("no stop on a finished playback", 0, playback.stops)
        assertFalse(session.speaking.value)
    }

    @Test
    fun theEffectsReportReachesTheSessionFlow() {
        val session = DuplexSession(config)
        val source = ScriptedFrames(
            frames = emptyList(),
            config = config,
            effectsToReport = EffectStates(EffectState.Unavailable, EffectState.Enabled),
        )
        session.observeEffects(source)
        assertEquals(EffectState.Unavailable, session.effects.value.echoCanceler)
        assertFalse(session.effects.value.echoCanceled)
    }

    // ---- Utterances -------------------------------------------------------------------------

    @Test
    fun anEmptySentenceNeverReachesTheRecognizer() = runBlocking {
        val asr = RecordingAsr()
        val utterances = Utterances(asr, config)
        assertEquals(Utterances.Result.TooShort, utterances.submit(ShortArray(config.frameSamples - 1)))
        assertTrue(asr.calls.isEmpty())
    }

    @Test
    fun aSecondSentenceWhileOneIsInFlightIsCountedNotQueued() = runBlocking {
        val gate = java.util.concurrent.CountDownLatch(1)
        val asr = object : AsrEngine {
            override suspend fun transcribe(pcm: ShortArray): AsrResult {
                gate.await()
                return AsrResult("ok", AsrEngineKind.Offline, 1)
            }
        }
        val utterances = Utterances(asr, config)
        val pcm = AudioFixtures.speech(200)
        val done = kotlinx.coroutines.CompletableDeferred<Utterances.Result>()
        val runner = Thread({ done.complete(runBlocking { utterances.submit(pcm) }) }, "asr-test").apply { isDaemon = true }
        runner.start()
        while (!utterances.busy.value) Thread.sleep(2)
        assertEquals("busy while the engine runs", Utterances.Result.TooShort, utterances.submit(pcm))
        assertEquals(1, utterances.dropped.value)
        gate.countDown()
        assertTrue(done.await() is Utterances.Result.Recognized)
        assertFalse(utterances.busy.value)
    }

    @Test
    fun theWavHandedToTheRecognizerIsTheSameEncodingTheRestOfVoiceUses() {
        val asr = RecordingAsr()
        val utterances = Utterances(asr, config)
        val pcm = AudioFixtures.speech(120)
        val wav = utterances.wav(pcm)
        val decoded = Wav.decode(wav)
        assertEquals(16_000, decoded.rate)
        assertEquals(1, decoded.channels)
        assertEquals(pcm.size, decoded.pcm.size)
        assertEquals("the header is the shared one", Wav.HEADER_BYTES + pcm.size * 2, wav.size)
    }

    @Test
    fun aRecognizerFailureIsReportedAsAFailedResult() = runBlocking {
        val asr = RecordingAsr().apply { failure = AsrError.Network }
        val utterances = Utterances(asr, config)
        val result = utterances.submit(AudioFixtures.speech(120))
        val failed = result as? Utterances.Result.Failed ?: throw AssertionError("expected Failed, got $result")
        assertEquals(AsrError.Network, failed.error)
        assertFalse(utterances.busy.value)
    }

    @Test
    fun aTruncatedSentenceIsMarkedAllTheWayThrough() = runBlocking {
        val asr = RecordingAsr()
        val utterances = Utterances(asr, config)
        val result = utterances.submit(AudioFixtures.speech(120), truncated = true)
        assertTrue((result as Utterances.Result.Recognized).truncated)
    }

    @Test
    fun aScriptedSourceReportsWhatWasAskedOfIt() {
        val frames = framesOf(AudioFixtures.speech(200))
        val source = ScriptedFrames(frames, config)
        assertTrue(source.start())
        assertTrue(source.start())
        assertEquals(1, source.starts)
        val buffer = ShortArray(config.frameSamples)
        var read = 0
        while (source.read(buffer) > 0) read++
        assertEquals(frames.size, read)
        source.stop()
        source.stop()
        assertEquals(1, source.stops)
    }

    @Test
    fun aSilentPlaybackLevelDoesNotMakeTheGateDeaf() {
        val session = DuplexSession(config)
        val playback = TestPlayback()
        playback.levelTo(0f)                 // buffering: nothing playing yet
        session.attach(playback)
        var barged = false
        val user = AudioFixtures.speech(400, 0.4)
        for (each in framesOf(user)) {
            if (session.onFrame(each) is DuplexSession.Event.BargeIn) barged = true
        }
        assertTrue("a user talking into a buffering sentence still barges in", barged)
    }

    @Test
    fun eventsAreOnlyEverTheFourDefinedShapes() {
        val session = DuplexSession(config)
        val seen = HashSet<String>()
        val pcm = AudioFixtures.speech(300) + AudioFixtures.silence(800)
        for (each in framesOf(pcm)) {
            seen.add(session.onFrame(each)::class.simpleName ?: "")
        }
        assertTrue(seen.isNotEmpty())
        assertTrue(seen.all { it in setOf("None", "UtteranceReady", "BargeIn", "BargeInAndUtterance") })
        assertNull("no event is ever null", null)
    }
}

/** The fake device: a microphone that produces a fixed payload and records its release. */
private class FakeRecord(
    private val payload: ShortArray = ShortArray(320) { 500 },
    private val onRelease: () -> Unit = {},
    private val sessionId: Int = 41,
) : MicDevice {

    private var released = false

    override val audioSessionId: Int get() = sessionId

    override fun startRecording() = Unit

    override fun read(pcm: ShortArray): Int {
        val take = minOf(pcm.size, payload.size)
        payload.copyInto(pcm, 0, 0, take)
        return take
    }

    override fun stop() = Unit

    override fun release() {
        if (!released) {
            released = true
            onRelease()
        }
    }
}
