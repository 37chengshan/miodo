package dev.pocketagent.voice

import java.util.Locale
import org.json.JSONObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The sink, recorded. It models the two things the contract is about: frames that were handed to
 * the track (even if a flush later drops them) and frames the device has rendered.
 *
 * With [autoRender] every written frame is immediately played; without it the frames queue up until
 * the test calls [render], which is how "level follows the head, not the download" and "stop clears
 * the queue" are observed.
 */
class RecordingSink(
    override val sampleRate: Int,
    private val autoRender: Boolean = true,
    private val writeDelayMs: Long = 0,
    /** False models a dead output: the device takes no audio at all. */
    private val acceptsWrites: Boolean = true,
) : AudioSink {

    private val lock = Any()

    /** Every accepted write, in order — the byte stream turned into samples. */
    val chunks = ArrayList<ShortArray>()

    var playCount = 0
    var flushCount = 0
    var releaseCount = 0
    var writes = 0
    /** Writes that *started* after pause+flush: a stop that leaked old frames. */
    var writesAfterFlush = 0
    /** Writes still in flight when the flush landed: frames that would re-enter the queue. */
    var writesAcrossFlush = 0
    var firstWriteAt = 0L
    var lastWriteAt = 0L
    /** When the write currently in the delay window began, so a flush can be ordered against it. */
    private var writeStartedAt = 0L

    private var written = 0L
    private var head = 0L
    private var queued = 0L
    private var flushed = false
    private var closed = false

    fun writtenFrames(): Long = synchronized(lock) { written }
    fun queuedFrames(): Long = synchronized(lock) { queued }
    fun allSamples(): ShortArray = synchronized(lock) {
        val total = chunks.sumOf { it.size }
        val out = ShortArray(total)
        var at = 0
        for (chunk in chunks) {
            chunk.copyInto(out, at)
            at += chunk.size
        }
        out
    }

    /** Pretends [frames] rendered: moves the playback head and drops them from the queue. */
    fun render(frames: Long) = synchronized(lock) {
        val take = minOf(frames, queued)
        queued -= take
        head += take
        Unit
    }

    fun headFrames(): Long = synchronized(lock) { head }

    override fun play() = synchronized(lock) {
        playCount++
        Unit
    }

    override fun write(pcm: ShortArray, count: Int): Int {
        if (!acceptsWrites) return 0
        val enteredFlushed: Boolean
        synchronized(lock) {
            if (closed) return 0
            // A real AudioTrack that was paused and flushed accepts nothing until playback resumes.
            // The engine must therefore stop on its own flag, and the sink must prove it did not
            // smuggle an old frame in through a write that started before the flush.
            if (flushed) {
                writesAfterFlush++
                return 0
            }
            writes++
            writeStartedAt = System.nanoTime()
            enteredFlushed = flushed
            val now = System.nanoTime()
            if (firstWriteAt == 0L) firstWriteAt = now
            lastWriteAt = now
        }
        if (writeDelayMs > 0) {
            try {
                Thread.sleep(writeDelayMs)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        synchronized(lock) {
            if (flushed) {
                // The write began before the flush but only landed after it. A real AudioTrack drops
                // those frames with the flush, so the sink must not count them — and the engine must
                // not have to hold a lock across its own blocking write to prevent them.
                writesAcrossFlush++
                return 0
            }
            chunks.add(pcm.copyOf(count))
            written += count
            if (autoRender) head += count else queued += count
            return count
        }
    }

    override fun framesWritten(): Long = writtenFrames()

    override fun playbackHeadFrames(): Long = headFrames()

    override fun pauseAndFlush() = synchronized(lock) {
        flushCount++
        flushed = true
        queued = 0
        Unit
    }

    override fun release() = synchronized(lock) {
        releaseCount++
        closed = true
        Unit
    }
}

/** A sink factory that hands out [RecordingSink]s and remembers the rates it was asked for. */
class RecordingSinks(
    private val autoRender: Boolean = true,
    private val writeDelayMs: Long = 0,
    private val acceptsWrites: Boolean = true,
) : AudioSinkFactory {

    val created = ArrayList<RecordingSink>()
    val rates = ArrayList<Int>()
    val last: RecordingSink get() = synchronized(created) { created.last() }

    override fun create(sampleRate: Int): AudioSink {
        val sink = RecordingSink(sampleRate, autoRender, writeDelayMs, acceptsWrites)
        synchronized(created) {
            created.add(sink)
            rates.add(sampleRate)
        }
        return sink
    }
}

/** A [TtsEngine] that records calls and lets the test drive its playback end to end. */
class FakeTtsEngine : TtsEngine {

    class Driven : Playback {
        private val _state = MutableStateFlow<PlaybackState>(PlaybackState.Buffering)
        override val state: StateFlow<PlaybackState> = _state.asStateFlow()
        private val _level = MutableStateFlow(0f)
        override val level: StateFlow<Float> = _level.asStateFlow()
        var stops = 0
            private set

        fun emit(next: PlaybackState) {
            _state.value = next
        }

        fun emitLevel(value: Float) {
            _level.value = value
        }

        override fun stop() {
            stops++
            _state.value = PlaybackState.Stopped
        }
    }

    val texts = ArrayList<String>()
    val voices = ArrayList<String?>()
    val driven = ArrayList<Driven>()
    /** A playback that is already finished, when the test does not need to drive one. */
    var immediate: PlaybackState? = null

    override fun speak(text: String, voice: String?): Playback {
        texts.add(text)
        voices.add(voice)
        val final = immediate
        if (final != null) return FixedPlayback(final)
        return Driven().also { driven.add(it) }
    }
}

/** A fake platform engine: the test decides whether a Chinese voice exists and when callbacks fire. */
class FakeSpeechEngine(private val chineseAvailable: Boolean = true) : SystemSpeechEngine {

    var stops = 0
    var shutsDown = 0
    val texts = ArrayList<String>()
    val voicesAsked = ArrayList<String?>()
    private var callbacks: Callbacks? = null

    private class Callbacks(
        val onStart: () -> Unit,
        val onDone: () -> Unit,
        val onError: (Int) -> Unit,
    )

    override fun isLanguageAvailable(locale: Locale): Boolean = chineseAvailable

    @Volatile var languageSelected: Locale? = null

    override fun selectLanguage(locale: Locale): Boolean {
        languageSelected = locale
        return chineseAvailable
    }

    override fun maxInputLength(): Int = maxLength

    /** The platform limit; a test lowers it to prove chunking without 4000 characters. */
    @Volatile var maxLength: Int = 4_000
    override fun voices(): List<String> = if (chineseAvailable) listOf("zh-cn-x-sfs-local", "zh-cn-x-ccc-local") else emptyList()

    override fun speak(text: String, voice: String?, onStart: () -> Unit, onDone: () -> Unit, onError: (Int) -> Unit) {
        texts.add(text)
        voicesAsked.add(voice)
        callbacks = Callbacks(onStart, onDone, onError)
    }

    /** The callbacks of the utterance currently queued; null once it finished. */
    private fun current(): Callbacks? = callbacks

    fun start() = callbacks?.onStart?.invoke() ?: throw AssertionError("nothing speaking")
    fun done() = callbacks?.onDone?.invoke() ?: throw AssertionError("nothing speaking")
    fun error(code: Int) = callbacks?.onError?.invoke(code) ?: throw AssertionError("nothing speaking")

    override fun stop() {
        stops++
    }

    override fun shutdown() {
        shutsDown++
    }
}

/** Polls a playback's state; the TTS worker does its work on its own thread by design. */
fun awaitState(
    playback: Playback,
    timeoutMs: Long = 5_000,
    description: String = "",
    predicate: (PlaybackState) -> Boolean,
): PlaybackState {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000L
    while (true) {
        val now = playback.state.value
        if (predicate(now)) return now
        if (System.nanoTime() > deadline) {
            throw AssertionError("state stayed $now ${if (description.isEmpty()) "" else "($description)"}")
        }
        Thread.sleep(2)
    }
}

fun awaitTerminal(playback: Playback, timeoutMs: Long = 5_000): PlaybackState =
    awaitState(playback, timeoutMs, "terminal") { it.terminal() }

/** Little-endian PCM16 bytes for the given samples, exactly what the service streams. */
fun pcmBytes(vararg samples: Short): ByteArray {
    val out = ByteArray(samples.size * 2)
    for (index in samples.indices) {
        out[index * 2] = (samples[index].toInt() and 0xFF).toByte()
        out[index * 2 + 1] = ((samples[index].toInt() shr 8) and 0xFF).toByte()
    }
    return out
}

/** A body of [frames] frames at constant amplitude, so its level is known ahead of time. */
fun constantPcm(frames: Int, amplitude: Short): ShortArray = ShortArray(frames) { amplitude }
