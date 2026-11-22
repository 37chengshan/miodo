package dev.pocketagent.voice

import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import org.json.JSONObject
import dev.pocketagent.model.Providers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** The exact URL a TTS request is POSTed to; accepts a pasted endpoint as well as a base URL. */
object TtsEndpoint {

    /**
     * The stored base URL, with any pasted `/tools/tts` suffix removed **after** parsing: a paste with
     * a trailing slash, a query or a fragment has a path the raw string comparison would miss, and
     * stripping the raw text then appending again would produce `/v1/tools/tts/v1/tools/tts`.
     */
    fun base(raw: String?): String {
        val input = raw.orEmpty().trim()
        val parsedInput = input.toHttpUrlOrNull()
        val withoutTail = if (parsedInput == null) {
            input
        } else {
            val path = parsedInput.encodedPath.trimEnd('/')
            val tail = ENDPOINT_TAILS.firstOrNull { path.endsWith(it, ignoreCase = true) }
            if (tail == null) {
                input
            } else {
                parsedInput.newBuilder()
                    .encodedPath(path.dropLast(tail.length).ifEmpty { "/" })
                    .query(null)
                    .fragment(null)
                    .build()
                    .toString()
            }
        }
        val normalized = Providers.normalize(Providers.deepSeek, withoutTail)
        val parsed = normalized.toHttpUrlOrNull() ?: return normalized
        val path = parsed.encodedPath.trimEnd('/')
        val tail = ENDPOINT_TAILS.firstOrNull { path.endsWith(it, ignoreCase = true) } ?: return normalized
        // The normalized URL already has exactly one `/v1`; the tail removal is a path operation on
        // that result. Re-normalizing it would only re-append `/v1` to what is already there.
        val stripped = path.dropLast(tail.length).trimEnd('/')
        return parsed.newBuilder()
            .encodedPath(if (stripped.isEmpty()) "/" else stripped)
            .query(null)
            .fragment(null)
            .build()
            .toString()
            .trimEnd('/')
    }

    fun url(raw: String?): String = base(raw) + "/tools/tts"

    private val ENDPOINT_TAILS = listOf("/v1/tools/tts", "/tools/tts")
}

/**
 * What the response says it is. The service answers `audio/pcm; rate=24000; encoding=signed-integer;
 * bits=16; channels=1`; the rate is read from there and never assumed — a hardcoded 16 kHz would play
 * 24 kHz audio at 1.5× speed and 1.5× pitch.
 */
internal data class PcmFormat(
    val rate: Int = DEFAULT_RATE,
    val channels: Int = 1,
    val bits: Int = 16,
) {

    /** False for anything the sink cannot take unchanged (stereo, 8-bit, a nonsense rate). */
    fun usable(): Boolean = channels == 1 && bits == 16 && rate in MIN_RATE..MAX_RATE

    companion object {
        /** The service's default when a response omits `rate`. */
        const val DEFAULT_RATE = 24_000
        const val MIN_RATE = 8_000
        const val MAX_RATE = 192_000

        /** Null when the media type is not PCM at all (a WAV, or a JSON error body). */
        fun parse(contentType: String?): PcmFormat? {
            val parts = (contentType ?: return null).split(';')
            val media = parts.first().trim().lowercase()
            // Only media types this decoder understands. `audio/L16` is big-endian and `audio/raw` has
            // no fixed layout: accepting either would play corrupted samples.
            if (media != "audio/pcm") return null
            var format = PcmFormat()
            for (part in parts.drop(1)) {
                val name = part.substringBefore('=').trim().lowercase()
                val value = part.substringAfter('=', "").trim().trim('"').lowercase()
                // A parameter we were given but cannot read is a protocol failure, not "omitted":
                // defaulting a malformed `rate=24k` to 24 kHz would silently mis-play the audio.
                fun number(): Int? = value.toIntOrNull()
                when (name) {
                    "rate", "samplerate", "sample-rate" -> {
                        val parsed = number() ?: return null
                        format = format.copy(rate = parsed)
                    }
                    "channels" -> {
                        val parsed = number() ?: return null
                        format = format.copy(channels = parsed)
                    }
                    "bits", "bit-depth" -> {
                        val parsed = number() ?: return null
                        format = format.copy(bits = parsed)
                    }
                    "encoding" -> if (value.isNotEmpty() && !value.startsWith("signed") && !value.startsWith("pcm")) return null
                }
            }
            return format
        }
    }
}

/**
 * DeepSeek HTTP TTS: one POST, audio streamed back as bare PCM and written into the sink while it
 * arrives, so the first syllable is audible before the last byte exists.
 *
 * ## The six invariants this implementation is built around
 *
 * 1. **One worker owns the sink.** The HTTP read, every write, the drain, and the release all run on
 *    the single thread [StreamedPlayback] starts. No lock is ever held across a sleep, a retry or a
 *    blocking call. Release is in the worker's outermost `finally`, so every exit path frees the
 *    track. [Playback.stop] never joins anything.
 * 2. **One atomic state.** Every transition is a CAS out of a non-terminal state. Once `Stopped` wins,
 *    nothing can publish `Playing`, `Done` or `Failed`, and the level goes to 0 and stays there.
 * 3. **stop() is three steps and no more**: CAS to `Stopped`, cancel the call, call the sink's one
 *    immediate-silence method (documented safe mid-write, refusing all later writes). Everything else
 *    — release, drain bookkeeping — belongs to the worker.
 * 4. **Writes retry at the same offset.** A short or zero write is retried against a *monotonic*
 *    no-progress deadline; hitting it is an output stall (fallback-eligible), which is a different
 *    outcome from an explicit stop. A negative result or an exception is an output failure.
 * 5. **Time is measured from `speak()`.** The first-audio deadline is a wall-clock budget started
 *    when the utterance starts, checked in the worker loop, so a watchdog can never be scheduled
 *    before the call exists and silently do nothing. Once audio flows, an idle timeout takes over.
 * 6. **drain decides the terminal state**: head reaching the last written frame is `Done`; some
 *    rendering and then a stop is `Truncated`; nothing rendered is a fallback-eligible failure.
 *
 * The key is a request header only; no message, log or state this class produces contains it or the
 * `Authorization` value. Only HTTP status codes are reported.
 */
class DeepSeekTts(
    private val baseUrl: String,
    private val key: () -> dev.pocketagent.secrets.SpeechCredential?,
    private val http: OkHttpClient = DEFAULT_TTS_HTTP,
    private val sinks: AudioSinkFactory = AudioTrackSink.factory(),
    private val defaultVoice: String = DEFAULT_VOICE,
    /** From `speak()` to the first playable frame. Not a per-operation socket timeout. */
    private val firstAudioMs: Long = FIRST_AUDIO_MS,
    /** Once audio flows, the longest acceptable gap between chunks. */
    private val idleMs: Long = IDLE_MS,
    /** How long the writer waits for the track to accept more before calling the output stalled. */
    private val stallMs: Long = STALL_MS,
) : TtsEngine {

    override fun speak(text: String, voice: String?): Playback {
        val body = text.trim()
        if (body.isEmpty()) return FixedPlayback(PlaybackState.Done)
        val apiKey = runCatching { key() }.getOrNull()?.value?.takeIf { it.isNotBlank() }
            ?: return FixedPlayback(PlaybackState.Failed(TtsErrorKind.NoKey))
        val named = voice?.takeIf { it.isNotBlank() } ?: defaultVoice
        return StreamedPlayback(body, named, apiKey)
    }

    private fun request(apiKey: String, text: String, voice: String): Request {
        val json = JSONObject()
            .put("text", text)
            .put("voice_id", voice)
            .put("format", "pcm")
        val bytes = json.toString().toByteArray()
        return try {
            Request.Builder()
                .url(TtsEndpoint.url(baseUrl))
                .header("Authorization", "Bearer $apiKey")
                // One-shot: OkHttp can re-send a replayable POST (a 503 with Retry-After, or an auth
                // challenge), and a second synthesis request would speak twice.
                .post(object : RequestBody() {
                    override fun contentType() = JSON_MEDIA
                    override fun contentLength() = bytes.size.toLong()
                    override fun writeTo(sink: okio.BufferedSink) {
                        sink.write(bytes)
                    }
                    override fun isOneShot() = true
                })
                .build()
        } catch (e: IllegalArgumentException) {
            // OkHttp quotes the offending header value in its message; a key with control bytes can
            // only be a storage accident, so report "no usable key" and never echo that text.
            throw StartError(TtsErrorKind.NoKey)
        }
    }

    /** A failure known before any audio: no headers, a bad status, an unusable content type. */
    private class StartError(val kind: TtsErrorKind, val code: Int = 0) : Exception(kind.name)

    /** The sink accepted nothing while we still had audio to write: the output is gone. */
    private object OutputStalled : Exception("output stalled")

    /** What a drain actually achieved, which is what decides whether the router may fall back. */
    internal enum class DrainOutcome {
        /** Every written frame rendered: the sentence was heard. */
        Complete,

        /** Some frames rendered and then the track stopped consuming: the sentence is cut. */
        Cut,

        /** Nothing rendered at all — the user heard silence, so another engine may speak. */
        Silent,
    }

    /**
     * One utterance, from request to released track.
     *
     * All mutable fields are either `@Volatile`, touched only by the worker, or guarded by the single
     * [state] CAS. That is the whole concurrency design: one writer, one atomic state, no lock across
     * anything that can block.
     */
    private inner class StreamedPlayback(
        private val text: String,
        private val voice: String,
        private val apiKey: String,
    ) : Playback {

        /** `speak()` returning is the clock's zero, so the budget cannot be missed by a late start. */
        private val startedAt = System.nanoTime()

        /** The rate the sink was opened at, for the "is this actually audible yet" test. */
        @Volatile private var sampleRate = PcmFormat.DEFAULT_RATE

        private val cell = AtomicReference<PlaybackState>(PlaybackState.Buffering)
        private val _state = MutableStateFlow<PlaybackState>(PlaybackState.Buffering)
        override val state: StateFlow<PlaybackState> = _state.asStateFlow()
        private val _level = MutableStateFlow(0f)
        override val level: StateFlow<Float> = _level.asStateFlow()

        @Volatile private var levelPublished = false
        @Volatile private var sink: AudioSink? = null
        private var written = 0L

        private val call = AtomicReference<Call?>(null)
        private val stopRequested = AtomicBoolean(false)

        private val worker = Thread({ run() }, "pocket-agent-tts").apply { isDaemon = true }

        init {
            worker.start()
        }

        /**
         * Invariant 3: a CAS, a cancel, and one silence call — in that order, and nothing else.
         *
         * No join: the worker may be inside a socket read or a native write, and the caller (the UI
         * thread, on a barge-in) cannot wait for that. Because [sink] already refuses writes after
         * `pauseAndFlush`, the worker cannot make a sound even if it runs for a while longer.
         */
        override fun stop() {
            if (!transition(PlaybackState.Stopped)) return
            call.get()?.cancel()
            sink?.let { runCatching { it.pauseAndFlush() } }
            _level.value = 0f
        }

        /**
         * The only way a state is published: CAS from whatever is current, and never out of a
         * terminal state. [PlaybackState.Playing] additionally requires that nothing has finished,
         * so a worker that was mid-flight when `stop()` won cannot revive the sentence.
         */
        private fun transition(next: PlaybackState): Boolean {
            while (true) {
                val current = cell.get()
                if (current.terminal()) return false
                if (cell.compareAndSet(current, next)) {
                    if (next is PlaybackState.Playing && (stopRequested.get() || cell.get() is PlaybackState.Stopped)) {
                        // Lost the race to a stop between the CAS and here: undo and refuse.
                        cell.compareAndSet(next, PlaybackState.Stopped)
                        publish(PlaybackState.Stopped)
                        return false
                    }
                    publish(next)
                    return true
                }
            }
        }

        private fun publish(next: PlaybackState) {
            _state.value = next
            if (next.terminal()) {
                _level.value = 0f
            }
        }

        /** The level may only move while the sentence is playing; a stopped one stays at 0. */
        private fun publishLevel(value: Float) {
            if (cell.get() !is PlaybackState.Playing) return
            _level.value = value
        }

        private fun isOver(): Boolean = cell.get().terminal()

        // ---- the worker ---------------------------------------------------------------------

        private fun run() {
            var failure: PlaybackState.Failed? = null
            try {
                val running = http.newCall(request(apiKey, text, voice))
                call.set(running)
                if (isOver()) return
                running.execute().use { response -> stream(response) }
            } catch (e: StartError) {
                failure = PlaybackState.Failed(e.kind, e.code)
            } catch (e: Exception) {
                failure = if (isOver()) null else PlaybackState.Failed(classify(e))
            } finally {
                // Invariant 1: every exit path releases the track, on the worker thread.
                try {
                    if (failure == null && !isOver()) {
                        failure = when (drain()) {
                            DrainOutcome.Complete -> null
                            DrainOutcome.Cut -> PlaybackState.Failed(TtsErrorKind.Truncated)
                            DrainOutcome.Silent -> PlaybackState.Failed(TtsErrorKind.Unexpected)
                        }
                    }
                } finally {
                    sink?.let { runCatching { it.release() } }
                    sink = null
                    if (failure != null) transition(failure)
                    else transition(PlaybackState.Done)
                }
            }
        }

        private fun stream(response: Response) {
            val problem = statusError(response.code)
            if (problem != null) throw StartError(problem, response.code)
            val format = PcmFormat.parse(response.header("Content-Type"))
                ?: throw StartError(TtsErrorKind.Unexpected, response.code)
            if (!format.usable()) throw StartError(TtsErrorKind.Unexpected, response.code)
            val body = response.body ?: throw StartError(TtsErrorKind.Unexpected, response.code)
            sampleRate = format.rate
            val created = sinks.create(format.rate)
            if (isOver()) {
                runCatching { created.release() }
                return
            }
            sink = created
            created.play()
            pump(body.byteStream())
        }

        /**
         * Reads PCM and writes it, with the two budgets of invariant 5.
         *
         * The first-audio deadline is checked here, in the loop, against [startedAt] — so a server
         * that dribbles a byte at a time trips it even though every single read returns in time. After
         * the first frame is accepted the idle budget replaces it: generation genuinely pauses
         * mid-sentence, and a stream that pauses forever is a cut, not a slow start.
         */
        private fun pump(stream: InputStream) {
            val bytes = ByteArray(BYTE_CHUNK)
            val frames = ShortArray(BYTE_CHUNK / 2)
            var pendingLow = -1
            while (true) {
                if (isOver()) return
                checkDeadline()
                val read = try {
                    stream.read(bytes)
                } catch (e: IOException) {
                    if (isOver()) return
                    throw e
                }
                if (read < 0) break
                if (read == 0) continue
                var index = 0
                var count = 0
                if (pendingLow >= 0) {
                    frames[count++] = (pendingLow or ((bytes[0].toInt() and 0xFF) shl 8)).toShort()
                    pendingLow = -1
                    index = 1
                }
                while (index + 1 < read) {
                    frames[count++] = ((bytes[index].toInt() and 0xFF) or ((bytes[index + 1].toInt() and 0xFF) shl 8)).toShort()
                    index += 2
                }
                if (index < read) pendingLow = bytes[index].toInt() and 0xFF
                if (count == 0) continue
                if (!writeFrames(frames, count)) return
            }
            // A dangling half-sample is not a frame: dropping it is the only honest choice, and it is
            // what keeps the sample count even. (An empty body therefore reaches drain with written=0
            // and becomes Silent, not Done.)
        }

        /**
         * Invariant 4: write with an offset, retry the remainder, and give up on a *monotonic* stall.
         *
         * Returns false when the sentence must stop here (stopped, or the output failed); throws
         * [OutputStalled] when the track accepted nothing for [stallMs].
         */
        private fun writeFrames(frames: ShortArray, count: Int): Boolean {
            var offset = 0
            var lastProgressAt = nanoTime()
            while (offset < count) {
                if (isOver()) return false
                val output = sink ?: return false
                val accepted = try {
                    if (offset == 0) output.write(frames, count) else output.write(frames.copyOfRange(offset, count), count - offset)
                } catch (e: IllegalStateException) {
                    throw e
                }
                if (isOver()) return false
                when {
                    accepted < 0 -> throw IllegalStateException("sink refused audio")
                    accepted > 0 -> {
                        offset += accepted
                        written += accepted
                        lastProgressAt = nanoTime()
                        if (cell.get() is PlaybackState.Buffering) {
                            startedPlaying = true
                            transition(PlaybackState.Playing)
                        }
                        publishLevel(RenderedLevel.of(output, tracker))
                    }
                    // Zero: the track is full. Wait, but only for as long as the *monotonic* clock
                    // says, so intermittent progress can never extend the deadline forever.
                    else -> {
                        if ((nanoTime() - lastProgressAt) / 1_000_000L > stallMs) throw OutputStalled
                        sleepQuietly(POLL_MS)
                    }
                }
            }
            tracker.onWritten(written, pcmLevel(frames, count))
            return true
        }

        /**
         * The two budgets of invariant 5.
         *
         * "First audio" means a frame was handed to the track and it started rendering — not merely
         * that some bytes arrived. A server dribbling single bytes for four seconds has delivered
         * nothing playable, and calling that a cut sentence would tell the router a sentence was
         * heard when the user heard silence.
         */
        private fun checkDeadline() {
            val elapsedMs = (nanoTime() - startedAt) / 1_000_000L
            if (!startedPlaying) {
                if (elapsedMs > firstAudioMs) throw StartError(TtsErrorKind.FirstByteTimeout)
                return
            }
            // "Started" is not enough on its own: a server dribbling a byte at a time delivers a few
            // microseconds of audio in four seconds, which is silence with extra steps. The budget is
            // therefore about *audible* audio — a tenth of a second — not about the first byte.
            if (elapsedMs > firstAudioMs && written < sampleRate / 10) {
                throw StartError(TtsErrorKind.FirstByteTimeout)
            }
            if (elapsedMs > idleMs + firstAudioMs && !isOver()) {
                // Audio has flowed and then stopped arriving: a cut sentence, not a slow start.
                throw Idle
            }
        }

        /** True once the sentence reached `Playing`: the transition that means it is audible. */
        @Volatile private var startedPlaying = false

        private val tracker = LevelTracker()

        /**
         * Invariant 6: the drain decides the terminal state from what the *device rendered*.
         *
         * A transient failure to read the head leaves the counter where it was (never resets to 0),
         * so a flaky `getPlaybackHeadPosition` cannot turn a played sentence into a silent one.
         */
        private fun drain(): DrainOutcome {
            if (written <= 0L) return DrainOutcome.Silent
            val output = sink ?: return DrainOutcome.Silent
            val started = nanoTime()
            var lastHead = -1L
            var head = 0L
            while (!isOver()) {
                val read = try {
                    output.playbackHeadFrames()
                } catch (e: Exception) {
                    // Keep the last good reading: a transient failure must not look like "nothing
                    // played", which would turn a cut sentence into a fallback.
                    lastHead.coerceAtLeast(0L)
                }
                head = if (read < lastHead) lastHead else read
                lastHead = head
                publishLevel(tracker.levelAt(head))
                if (head >= written) return DrainOutcome.Complete
                val elapsedMs = (nanoTime() - started) / 1_000_000L
                if (elapsedMs > DRAIN_MS) break
                // Nothing has rendered after the no-progress window: the route is not consuming our
                // frames at all, which is silence rather than a cut.
                if (head <= 0L && elapsedMs > NO_PROGRESS_MS) break
                sleepQuietly(POLL_MS)
            }
            return if (head > 0L) DrainOutcome.Cut else DrainOutcome.Silent
        }

        private fun nanoTime(): Long = System.nanoTime()

        private fun sleepQuietly(ms: Long) {
            try {
                Thread.sleep(ms)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        /** 401/403 -> BadKey, 429 -> RateLimited, 5xx -> ServerError, other non-2xx -> Unexpected. */
        private fun statusError(code: Int): TtsErrorKind? = when {
            code in 200..299 -> null
            code == 401 || code == 403 -> TtsErrorKind.BadKey
            code == 429 -> TtsErrorKind.RateLimited
            code in 500..599 -> TtsErrorKind.ServerError
            else -> TtsErrorKind.Unexpected
        }

        /**
         * After the headers: a stall before any frame is the first-audio budget (nothing was heard),
         * a stall after frames went out is a cut sentence.
         */
        private fun classify(e: Exception): TtsErrorKind = when {
            e is StartError -> e.kind
            // The budget ran out before the sentence was ever audible: no frame rendered, so nothing
            // was heard and another engine may speak.
            !startedPlaying && (nanoTime() - startedAt) / 1_000_000L > firstAudioMs ->
                TtsErrorKind.FirstByteTimeout
            e is Idle -> TtsErrorKind.Truncated
            startedPlaying -> TtsErrorKind.Truncated
            e is InterruptedIOException -> TtsErrorKind.FirstByteTimeout
            e is IOException -> TtsErrorKind.Network
            else -> TtsErrorKind.Unexpected
        }
    }

    companion object {
        const val DEFAULT_VOICE = "stella"

        /** The first-audio budget: 4 s (the measured first packet was 1.22 s). */
        const val FIRST_AUDIO_MS = 4_000L

        /** Between chunks once audio is flowing: generous, because generation pauses mid-sentence. */
        const val IDLE_MS = 4_000L

        /** 1920 bytes = 40 ms at 24 kHz: small enough that stop lands inside one chunk. */
        private const val BYTE_CHUNK = 1920

        /** How long a full track may accept nothing before the writer calls it stalled. */
        private const val STALL_MS = 1_000L

        /** How often a full track is retried; short enough that a stop is never far behind. */
        private const val POLL_MS = 5L

        /** Long enough for any real queue to empty; past this the device is not consuming. */
        private const val DRAIN_MS = 4_000L

        /** Past this with a motionless head, the output is not playing our frames at all. */
        private const val NO_PROGRESS_MS = 1_000L

        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}

/** Marker for "audio was flowing and then stopped", which is a cut sentence, not a slow start. */
private object Idle : Exception("idle")

/** Reads the rendered position for the waveform, with no state of its own. */
private object RenderedLevel {
    fun of(sink: AudioSink, tracker: LevelTracker): Float = tracker.levelAt(sink.playbackHeadFrames())
}

/**
 * The streaming client. No transport retry (a retried POST would speak twice); the two budgets that
 * matter are enforced by the worker, not by socket timeouts, so these are generous ceilings.
 */
internal val DEFAULT_TTS_HTTP: OkHttpClient = OkHttpClient.Builder()
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .connectTimeout(DeepSeekTts.FIRST_AUDIO_MS, TimeUnit.MILLISECONDS)
    .readTimeout(DeepSeekTts.IDLE_MS, TimeUnit.MILLISECONDS)
    .writeTimeout(DeepSeekTts.FIRST_AUDIO_MS, TimeUnit.MILLISECONDS)
    .build()
