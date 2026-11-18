package dev.pocketagent.voice

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * One utterance's life. The five terminal states are mutually exclusive and arrive exactly once.
 *
 * - [Buffering]: the request is out (or the system engine is initializing), no audio yet.
 * - [Playing]: audio is in the sink; [Playback.level] follows the *rendered* position from here on.
 * - [Done]: every frame that was written has actually played.
 * - [Stopped]: [Playback.stop] won the race; nothing written after it is heard.
 * - [Failed]: [kind] says where it broke; [code] is the HTTP status when there was one, 0 otherwise.
 */
sealed interface PlaybackState {
    data object Buffering : PlaybackState
    data object Playing : PlaybackState
    data object Done : PlaybackState
    data object Stopped : PlaybackState
    data class Failed(val kind: TtsErrorKind, val code: Int = 0) : PlaybackState
}

/**
 * Every way speech fails, chosen so the UI can name a next step without reading a message.
 * No message from this module ever contains a key, an `Authorization` header or a response body.
 */
enum class TtsErrorKind {
    /** No key was configured for the cloud engine. */
    NoKey,

    /** DNS, connect, reset, TLS: the request never got a usable answer. */
    Network,

    /** 401/403: the service rejected the key. */
    BadKey,

    /** 429. */
    RateLimited,

    /** 5xx. */
    ServerError,

    /** No headers/first byte within the first-byte budget (4 s by default). Nothing was heard. */
    FirstByteTimeout,

    /** The stream died after audio had started; the sentence is cut, [TtsRouter] does not replay it. */
    Truncated,

    /** The system engine has no Chinese voice (or no engine at all). */
    NoVoice,

    /** Any other status or protocol shape. */
    Unexpected,
}

/**
 * The one handle a caller holds. [state] and [level] are safe to collect from any thread; [stop] is
 * idempotent and returns only once silence is already in effect (track paused and flushed), so the
 * next sentence can start from a clean queue.
 */
interface Playback {
    val state: StateFlow<PlaybackState>

    /**
     * 0..1, smoothed, for the waveform. Aligned to what the speaker is *rendering* (AudioTrack
     * playback head), never to download progress; 0 before the first rendered frame and after the
     * end. [SystemTts] reports 0 throughout: the system engine exposes no rendered audio.
     */
    val level: StateFlow<Float>

    /** Idempotent. Silences immediately, cancels the HTTP call, and writes no further old frames. */
    fun stop()
}

/** Text in, speech out. [voice] is the provider's id (`stella`, `tide`) or the system voice name. */
interface TtsEngine {
    fun speak(text: String, voice: String? = null): Playback
}

/** A playback that is already finished when it is handed over (empty text, missing key). */
internal class FixedPlayback(final: PlaybackState) : Playback {
    private val _state = MutableStateFlow(final)
    override val state: StateFlow<PlaybackState> = _state.asStateFlow()
    private val _level = MutableStateFlow(0f)
    override val level: StateFlow<Float> = _level.asStateFlow()
    override fun stop() = Unit
}

/** True for Done/Stopped/Failed: nothing more will happen to this playback. */
internal fun PlaybackState.terminal(): Boolean =
    this is PlaybackState.Done || this is PlaybackState.Stopped || this is PlaybackState.Failed

/**
 * Root-mean-square of the first [count] frames, curved so quiet speech still moves the bar — the
 * same curve [Recorder] uses, so the listen and speak waveforms look like one product.
 * In place: a per-chunk copy would allocate on the audio path.
 */
internal fun pcmLevel(frames: ShortArray, count: Int): Float {
    if (count <= 0) return 0f
    var sum = 0.0
    for (index in 0 until count) {
        val value = frames[index].toDouble()
        sum += value * value
    }
    val rms = kotlin.math.sqrt(sum / count) / 32768.0
    return (kotlin.math.sqrt(rms) * 1.4).coerceIn(0.0, 1.0).toFloat()
}

/**
 * Folds `AudioTrack.playbackHeadPosition` into one monotonic frame count.
 *
 * The head is a **cumulative unsigned 32-bit** frame counter: it runs past the buffer size and wraps
 * at 2³². (It is *not* a ring index — clamping to `bufferSizeInFrames` freezes the waveform after one
 * buffer and makes the drain wait unreachable.) Android also resets it to 0 on `flush()`/`stop()`.
 *
 * So each reading is interpreted as unsigned and the delta from the previous reading is accumulated
 * modulo 2³². A reading lower than the previous one is either a wrap or a reset; both are handled the
 * only way the frames themselves can be: the runtime cannot tell them apart, and it does not need
 * to — a reset happens only on flush/stop, where the sink has already stopped counting.
 */
internal class HeadCounter {

    /** Frames accumulated so far, the number the waveform and the drain wait use. */
    var frames: Long = 0L
        private set

    private var lastRaw = -1L

    /** @param raw the raw 32-bit value, already masked on the way in by the caller. */
    fun advance(raw: Long): Long {
        val unsigned = raw and MASK_32
        if (lastRaw < 0) {
            lastRaw = unsigned
            frames = unsigned
            return frames
        }
        // Unsigned subtraction modulo 2^32: correct for a normal increment *and* for the wrap.
        val delta = (unsigned - lastRaw) and MASK_32
        lastRaw = unsigned
        // A flush resets the head to 0; that shows up as a huge delta (2^32 − previous). Treat any
        // delta larger than the encoder could ever produce as a reset, not as 4 billion played frames.
        frames += if (delta > MAX_PLAUSIBLE_DELTA) 0 else delta
        return frames
    }

    /** The track was flushed or replaced: the next reading starts a new count from its own value. */
    fun reset() {
        lastRaw = -1L
    }

    private companion object {
        const val MASK_32 = 0xFFFF_FFFFL

        /**
         * A single poll can only ever see this much progress. 10 s at 192 kHz is far beyond any
         * real buffer, so anything larger is the head having been reset rather than played.
         */
        const val MAX_PLAUSIBLE_DELTA = 10L * 192_000L
    }
}

/**
 * The audio output, behind an interface: [AudioTrack] exists only on a device, while every rule
 * this module has (stop is silent, no frames after stop, level follows the head) is testable with a
 * fake that records writes.
 *
 * Frames are mono 16-bit at [sampleRate]. [write] blocks only until the track has room, exactly like
 * `AudioTrack.write(short[], …, WRITE_BLOCKING)`.
 */
interface AudioSink {
    val sampleRate: Int

    /** Starts rendering. Called once, after construction, before the first [write]. */
    fun play()

    /** Writes [count] frames; returns how many were accepted. */
    fun write(pcm: ShortArray, count: Int): Int

    /** Frames handed to the track so far (the writer's count, not the rendered position). */
    fun framesWritten(): Long

    /** Frames the device has actually rendered; monotonic even when the driver wraps its counter. */
    fun playbackHeadFrames(): Long

    /** The silent cut: `pause()` + `flush()`. Must be safe to call from another thread mid-write. */
    fun pauseAndFlush()

    fun release()
}

/** One sink per playback, created once the sample rate from the response is known. */
fun interface AudioSinkFactory {
    fun create(sampleRate: Int): AudioSink
}

/**
 * Where the rendered position is, and how loud that spot was.
 *
 * The writer records one window per written chunk; the poller asks for the window under the
 * playback head, then drops everything before it. Nothing is guessed from how much has arrived.
 */
internal class LevelTracker {

    private class Window(val startFrame: Long, val endFrame: Long, val level: Float)

    private val windows = ArrayDeque<Window>()
    private var lastEndFrame = 0L

    /** Called by the writer after a chunk of [frames] frames; [level] is that chunk's RMS. */
    fun onWritten(frames: Long, level: Float) {
        synchronized(windows) {
            windows.addLast(Window(lastEndFrame, frames, level))
            lastEndFrame = frames
            // 2 s of 20 ms windows is more than any waveform shows.
            while (windows.size > MAX_WINDOWS) windows.removeFirst()
        }
    }

    /**
     * The level of the chunk the speaker is *in*: [head] must have entered it (`start < head`), so
     * audio that has arrived but not been rendered reports 0. Past the last frame it is silent.
     */
    fun levelAt(head: Long): Float {
        if (head <= 0L) return 0f
        synchronized(windows) {
            while (windows.isNotEmpty() && windows.first().endFrame <= head) windows.removeFirst()
            return windows.firstOrNull()?.level ?: 0f
        }
    }

    private companion object {
        const val MAX_WINDOWS = 100
    }
}
