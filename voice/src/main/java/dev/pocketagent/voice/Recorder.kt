package dev.pocketagent.voice

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import kotlin.math.sqrt

/**
 * One recording: 16 kHz mono PCM16, exactly what both engines and the services expect.
 *
 * The UI owns the bar; the recorder owns the limits. Recording stops itself at 120 s
 * ([autoStopped] turns true, [recording] false) and the samples captured so far stay available for
 * [stop]. [cancel] throws them away. All three flows are safe to collect from any thread.
 */
interface Recorder {
    /** 0..1, already smoothed for a waveform. */
    val level: StateFlow<Float>

    /** Milliseconds captured so far. */
    val elapsedMs: StateFlow<Long>

    val recording: StateFlow<Boolean>

    /** The 120 s cap ended this recording; the UI should close the bar and call [stop]. */
    val autoStopped: StateFlow<Boolean>

    /** False when the microphone (or the debug WAV) could not be opened. */
    fun start(): Boolean

    /** Ends the capture and returns everything captured (never null, may be empty). */
    fun stop(): ShortArray

    /** Ends the capture and discards it. */
    fun cancel()
}

/** The 120 s / 8 MiB rules, as plain functions so they are testable without a device. */
internal object RecordingCap {

    fun reached(samples: Int): Boolean = samples >= AsrLimits.MAX_SAMPLES

    /** Root-mean-square level with a mild curve so quiet speech still moves the waveform. */
    fun level(chunk: ShortArray): Float {
        if (chunk.isEmpty()) return 0f
        var sum = 0.0
        for (sample in chunk) {
            val value = sample.toDouble()
            sum += value * value
        }
        val rms = sqrt(sum / chunk.size) / 32768.0
        return (sqrt(rms) * 1.4).coerceIn(0.0, 1.0).toFloat()
    }

    /** Smoothing that keeps the bar from flickering between buffers. */
    fun smooth(previous: Float, next: Float): Float = previous * 0.6f + next * 0.4f
}

/** The microphone. One daemon thread per recording, nothing allocated per buffer beyond the chunk. */
class AudioRecordRecorder(
    private val source: Int = MediaRecorder.AudioSource.VOICE_RECOGNITION,
) : Recorder {

    private val _level = MutableStateFlow(0f)
    private val _elapsed = MutableStateFlow(0L)
    private val _recording = MutableStateFlow(false)
    private val _autoStopped = MutableStateFlow(false)

    override val level: StateFlow<Float> = _level.asStateFlow()
    override val elapsedMs: StateFlow<Long> = _elapsed.asStateFlow()
    override val recording: StateFlow<Boolean> = _recording.asStateFlow()
    override val autoStopped: StateFlow<Boolean> = _autoStopped.asStateFlow()

    private val lock = Any()
    private var engine: AudioRecord? = null
    private var worker: Thread? = null
    private var samples: ShortArray = ShortArray(0)
    private var captured = 0
    @Volatile private var stopRequested = false
    @Volatile private var cancelled = false

    override fun start(): Boolean = synchronized(lock) {
        if (_recording.value) return false
        val minBuffer = AudioRecord.getMinBufferSize(Wav.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuffer <= 0) return false
        val record = try {
            AudioRecord(source, Wav.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuffer * 2)
        } catch (e: Exception) {
            return false
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return false
        }
        samples = ShortArray(CHUNK * 256)
        captured = 0
        stopRequested = false
        cancelled = false
        _level.value = 0f
        _elapsed.value = 0L
        _autoStopped.value = false
        _recording.value = true
        engine = record
        val thread = Thread({ capture(record) }, "pocket-agent-recorder").apply { isDaemon = true }
        worker = thread
        try {
            record.startRecording()
        } catch (e: IllegalStateException) {
            _recording.value = false
            record.release()
            engine = null
            worker = null
            return false
        }
        thread.start()
        true
    }

    private fun capture(record: AudioRecord) {
        val chunk = ShortArray(CHUNK)
        var smoothed = 0f
        try {
            while (!stopRequested && !RecordingCap.reached(captured)) {
                val read = record.read(chunk, 0, chunk.size)
                if (read <= 0) break
                if (cancelled) break
                append(chunk, read)
                smoothed = RecordingCap.smooth(smoothed, RecordingCap.level(chunk))
                _level.value = smoothed
                _elapsed.value = captured * 1000L / Wav.RATE
            }
        } catch (e: Exception) {
            // A revoked microphone or a device hiccup ends the take; stop() still returns what we have.
        } finally {
            _level.value = 0f
            _recording.value = false
            if (!stopRequested && RecordingCap.reached(captured) && !cancelled) _autoStopped.value = true
        }
    }

    private fun append(chunk: ShortArray, read: Int) {
        val limit = AsrLimits.MAX_SAMPLES + CHUNK
        val take = minOf(read, limit - captured)
        if (take <= 0) return
        val needed = captured + take
        if (needed > samples.size) {
            val grown = samples.copyOf(minOf(maxOf(needed, samples.size * 2), limit))
            grown.copyInto(samples)
            samples = grown
        }
        chunk.copyInto(samples, captured, 0, take)
        captured = needed
    }

    override fun stop(): ShortArray = synchronized(lock) {
        stopRequested = true
        worker?.let { thread ->
            try {
                thread.join(1_000)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        worker = null
        engine?.let { record ->
            runCatching { record.stop() }
            runCatching { record.release() }
        }
        engine = null
        _recording.value = false
        _level.value = 0f
        val result = samples.copyOf(captured)
        samples = ShortArray(0)
        captured = 0
        if (cancelled) ShortArray(0) else result
    }

    override fun cancel() = synchronized(lock) {
        cancelled = true
        stopRequested = true
        worker?.let { thread ->
            try {
                thread.join(500)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        worker = null
        engine?.let { record ->
            runCatching { record.stop() }
            runCatching { record.release() }
        }
        engine = null
        samples = ShortArray(0)
        captured = 0
        _recording.value = false
        _level.value = 0f
        _elapsed.value = 0L
        Unit
    }

    private companion object {
        /** 1024 samples = 64 ms of audio per read. */
        const val CHUNK = 1024
    }
}

/**
 * Debug only: the same [Recorder] contract, fed by a WAV file instead of the microphone (the
 * emulator runs with `-no-audio`). Used when `MainActivity` receives `--es voiceWav <path>`; the
 * rest of the pipeline — encode, limits, engine choice — is identical.
 */
class WavFileRecorder(private val file: File) : Recorder {

    private val _level = MutableStateFlow(0f)
    private val _elapsed = MutableStateFlow(0L)
    private val _recording = MutableStateFlow(false)
    private val _autoStopped = MutableStateFlow(false)

    override val level: StateFlow<Float> = _level.asStateFlow()
    override val elapsedMs: StateFlow<Long> = _elapsed.asStateFlow()
    override val recording: StateFlow<Boolean> = _recording.asStateFlow()
    override val autoStopped: StateFlow<Boolean> = _autoStopped.asStateFlow()

    private var samples: ShortArray = ShortArray(0)
    private var worker: Thread? = null
    @Volatile private var cancelled = false

    override fun start(): Boolean {
        if (_recording.value) return false
        val decoded = try {
            Wav.decode(file.readBytes())
        } catch (e: Exception) {
            return false
        }
        val pcm = Wav.resample(decoded.pcm, decoded.rate)
        cancelled = false
        samples = if (pcm.size > AsrLimits.MAX_SAMPLES) pcm.copyOf(AsrLimits.MAX_SAMPLES) else pcm
        _autoStopped.value = pcm.size > AsrLimits.MAX_SAMPLES
        _recording.value = true
        _elapsed.value = 0L
        // Replay the envelope over a fixed beat so the waveform moves, then report done.
        val thread = Thread({
            val steps = 24
            val step = (samples.size / steps).coerceAtLeast(1)
            var smoothed = 0f
            for (i in 0 until steps) {
                if (cancelled) break
                val from = i * step
                val to = minOf(samples.size, from + step)
                if (from >= to) break
                smoothed = RecordingCap.smooth(smoothed, RecordingCap.level(samples.copyOfRange(from, to)))
                _level.value = smoothed
                _elapsed.value = to * 1000L / Wav.RATE
                try {
                    Thread.sleep(40)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            _level.value = 0f
            _recording.value = false
        }, "pocket-agent-recorder-wav").apply { isDaemon = true }
        worker = thread
        thread.start()
        return true
    }

    override fun stop(): ShortArray {
        cancelled = false
        worker?.let {
            try {
                it.join(1_500)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        worker = null
        _recording.value = false
        _level.value = 0f
        val result = samples
        samples = ShortArray(0)
        return result
    }

    override fun cancel() {
        cancelled = true
        worker?.let {
            try {
                it.join(500)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        worker = null
        samples = ShortArray(0)
        _recording.value = false
        _level.value = 0f
        _elapsed.value = 0L
    }
}

/** Debug-only switch for the emulator (no microphone): a WAV file on the device replaces the mic. */
object VoiceTestHook {
    @Volatile
    var wavPath: String? = null
}

/** What the recording bar should use right now. */
object Recorders {
    fun create(context: Context): Recorder {
        val override = VoiceTestHook.wavPath
        return if (override != null) WavFileRecorder(File(override)) else AudioRecordRecorder()
    }
}
