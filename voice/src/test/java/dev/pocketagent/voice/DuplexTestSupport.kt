package dev.pocketagent.voice

import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Synthetic audio for the duplex tests. Nothing here is a real recording: the point of a fixture is
 * to be exactly reproducible, so a failure names a threshold and a length, not "sounded speechy".
 *
 * Four shapes cover every rule the task asks about:
 * - [silence] — a quiet room (dither, so no frame is bit-identical to another and nothing divides by
 *   a zero-length buffer);
 * - [speech] — a voiced harmonic stack (a fundamental plus formants), the cheapest waveform that a
 *   VAD reads as speech rather than as a tone;
 * - [echo] — the same speech shape *scaled*, standing in for the cat's voice coming back;
 * - [speechOverEcho] — two-talker audio, the only case a barge-in may fire on.
 */
object AudioFixtures {

    /** −60 dBFS of white noise: a room, not a signal. */
    fun silence(ms: Int, seed: Int = 7): ShortArray {
        val random = java.util.Random(seed.toLong())
        return ShortArray(samples(ms)) { (random.nextGaussian() * 32768.0 * 0.001).toInt().toShort() }
    }

    /** A voiced 150 Hz stack with two formant-ish partials; amplitude is linear 0..1 full scale. */
    fun speech(ms: Int, amplitude: Double = 0.25, fundamental: Double = 150.0): ShortArray {
        val count = samples(ms)
        val out = ShortArray(count)
        val rate = 16_000.0
        for (index in 0 until count) {
            val t = index / rate
            // Sliding pitch (±8 Hz at 4 Hz) so it is not a pure tone, plus two partials for voice.
            val pitch = fundamental + 8.0 * sin(2.0 * PI * 4.0 * t)
            val phase = 2.0 * PI * pitch * t
            val value = 0.62 * sin(phase) + 0.28 * sin(2.0 * phase) + 0.10 * sin(3.0 * phase)
            out[index] = (value * amplitude * 32_767.0).toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    /** The cat's own voice returning through the microphone: the speech shape at a lower level. */
    fun echo(ms: Int, amplitude: Double = 0.25): ShortArray = speech(ms, amplitude)

    /** Two talkers: the far end scaled down, plus the near end on top of it. */
    fun speechOverEcho(nearMs: Int, near: Double = 0.35, far: Double = 0.25): ShortArray {
        val farPcm = echo(nearMs, far)
        val nearPcm = speech(nearMs, near, fundamental = 240.0)
        return ShortArray(minOf(farPcm.size, nearPcm.size)) { index ->
            (farPcm[index].toInt() + nearPcm[index].toInt()).coerceIn(-32768, 32767).toShort()
        }
    }

    /** Linear RMS, so a test can state what a fixture actually is rather than what it is called. */
    fun rms(pcm: ShortArray): Float = FrameLevels.linear(pcm)

    /** Display-scale level, the scale a [Playback] reports. */
    fun display(pcm: ShortArray): Float = FrameLevels.display(pcm)

    fun samples(ms: Int, rate: Int = 16_000): Int = rate * ms / 1000

    /**
     * A speech-shaped buffer of exactly [ms] at 16 kHz, written as a 16-bit mono WAV. Used to check
     * that the duplex path hands the recognizer the same encoding the rest of `:voice` uploads.
     */
    fun wavOf(ms: Int, amplitude: Double = 0.25): ByteArray = Wav.encode(speech(ms, amplitude))

    /** A synthetic frame stream: yields [frames] frames of [frame] content, in order. */
    fun framed(pcm: ShortArray, frameSamples: Int): List<ShortArray> {
        val frames = ArrayList<ShortArray>(pcm.size / frameSamples + 1)
        var at = 0
        while (at < pcm.size) {
            val end = minOf(pcm.size, at + frameSamples)
            frames.add(pcm.copyOfRange(at, end))
            at = end
        }
        return frames
    }

    /**
     * A test resource WAV, generated once by `TestResourceGenerator` and committed: the fixture a
     * device session can replay is the same bytes every run, not a file that appears on first use.
     */
    fun resource(name: String): ByteArray {
        val stream = AudioFixtures::class.java.classLoader
            ?.getResourceAsStream("duplex/$name")
            ?: throw AssertionError("missing test resource duplex/$name")
        return stream.use { it.readBytes() }
    }
}

/** A [FrameSource] that hands out a scripted list of frames and records what was asked of it. */
class ScriptedFrames(
    private val frames: List<ShortArray>,
    override val config: DuplexConfig = DuplexConfig.DEFAULT,
    private val effectsToReport: EffectStates = EffectStates(EffectState.Enabled, EffectState.Enabled),
) : FrameSource {

    private val _running = kotlinx.coroutines.flow.MutableStateFlow(false)
    override val running: kotlinx.coroutines.flow.StateFlow<Boolean> = _running

    @Volatile override var effects: EffectStates = effectsToReport

    private var at = 0
    var starts = 0
        private set
    var stops = 0
        private set

    override fun start(): Boolean {
        if (_running.value) return true
        starts++
        _running.value = true
        return true
    }

    override fun stop() {
        if (!_running.value) return
        stops++
        _running.value = false
    }

    override fun read(pcm: ShortArray): Int {
        if (!_running.value) return 0
        if (at >= frames.size) return 0
        val frame = frames[at++]
        val take = minOf(frame.size, pcm.size)
        frame.copyInto(pcm, 0, 0, take)
        return take
    }

    /** Frames still unread. */
    val remaining: Int get() = frames.size - at
}

/** A [Playback] whose level and state a test drives frame by frame. */
class TestPlayback(initial: PlaybackState = PlaybackState.Playing) : Playback {

    private val _state = kotlinx.coroutines.flow.MutableStateFlow<PlaybackState>(initial)
    override val state: kotlinx.coroutines.flow.StateFlow<PlaybackState> = _state
    private val _level = kotlinx.coroutines.flow.MutableStateFlow(0f)
    override val level: kotlinx.coroutines.flow.StateFlow<Float> = _level

    var stops = 0
        private set

    override fun stop() {
        stops++
        _state.value = PlaybackState.Stopped
        _level.value = 0f
    }

    fun levelTo(value: Float) {
        _level.value = value
    }

    /** The sentence started playing (a real engine's update). */
    fun start() {
        _state.value = PlaybackState.Playing
    }

    fun finish() {
        _state.value = PlaybackState.Done
        _level.value = 0f
    }

    fun fail(kind: TtsErrorKind = TtsErrorKind.Network) {
        _state.value = PlaybackState.Failed(kind)
        _level.value = 0f
    }
}

/** A recognizer that records what it was given; the duplex tests never touch a real engine. */
class RecordingAsr(
    private var outcome: (ShortArray) -> String = { "识别结果" },
) : AsrEngine {

    val calls = ArrayList<ShortArray>()
    var failure: AsrError? = null

    override suspend fun transcribe(pcm: ShortArray): AsrResult {
        calls.add(pcm)
        failure?.let { throw it }
        return AsrResult(outcome(pcm), AsrEngineKind.Offline, 12)
    }

    /** Squared sample sum, so a test can assert the PCM reached the engine unmodified. */
    fun energyOfLastCall(): Double {
        val pcm = calls.last()
        var sum = 0.0
        for (sample in pcm) sum += sample.toDouble() * sample
        return sqrt(sum)
    }
}
