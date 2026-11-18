package dev.pocketagent.voice

import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
        // Strip the tail from the *parsed* input first. `Providers.normalize` keeps a path that already
        // contains `/v1`, so a pasted endpoint survives it and the append below would double it.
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
 * bits=16; channels=1`; the rate is read from there and never assumed — a hardcoded 16 kHz would
 * play 24 kHz audio at 1.5× speed and 1.5× pitch.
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
            // Only media types this decoder actually understands. `audio/L16` is big-endian and
            // `audio/raw` has no fixed layout: accepting either would play corrupted samples, which
            // is worse than saying "unexpected protocol answer".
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
                        val parsedRate = number() ?: return null
                        format = format.copy(rate = parsedRate)
                    }
                    "channels" -> {
                        val parsedChannels = number() ?: return null
                        format = format.copy(channels = parsedChannels)
                    }
                    "bits", "bit-depth" -> {
                        val parsedBits = number() ?: return null
                        format = format.copy(bits = parsedBits)
                    }
                    // Unknown encodings mean bytes we cannot interpret; "signed-integer"/"pcm" are ours.
                    "encoding" -> if (value.isNotEmpty() && !value.startsWith("signed") && !value.startsWith("pcm")) return null
                }
            }
            return format
        }
    }
}

/**
 * DeepSeek HTTP TTS: one POST, audio streamed back as bare PCM and written into the sink while it
 * arrives — no whole-clip buffer, so the first syllable is audible before the last byte exists.
 *
 * Cancellation is the hard part, so it is one rule: every frame is written under [writeLock], and
 * [Playback.stop] takes that lock, sets the stop flag, cancels the HTTP call and pauses+flushes the
 * track. A frame that would have been written after the flush therefore never reaches the device.
 *
 * The key is a request header only; no message, log or state this class produces contains it or the
 * `Authorization` value. Only HTTP status codes are reported.
 */
class DeepSeekTts(
    private val baseUrl: String,
    private val key: () -> String?,
    private val http: OkHttpClient = DEFAULT_TTS_HTTP,
    private val sinks: AudioSinkFactory = AudioTrackSink.factory(),
    private val defaultVoice: String = DEFAULT_VOICE,
    /**
     * The first-audio budget: from the start of the attempt to the first *playable* frame. Not a
     * per-operation timeout — three seconds of headers plus three seconds of body is six seconds of
     * silence, which is exactly what this one monotonic deadline prevents.
     */
    private val firstAudioMs: Long = FIRST_AUDIO_MS,
    /** Once audio is flowing, the longest acceptable gap between chunks. */
    private val idleMs: Long = IDLE_MS,
) : TtsEngine {

    override fun speak(text: String, voice: String?): Playback {
        val body = text.trim()
        if (body.isEmpty()) return FixedPlayback(PlaybackState.Done)
        val apiKey = runCatching { key() }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: return FixedPlayback(PlaybackState.Failed(TtsErrorKind.NoKey))
        val named = voice?.takeIf { it.isNotBlank() } ?: defaultVoice
        return StreamedPlayback(body, named, apiKey)
    }

    /**
     * The client this budget needs: a read timeout that is only the transport's floor, because the
     * real first-audio deadline is enforced by the worker against [firstAudioMs], and the idle
     * timeout against [idleMs]. A single read timeout cannot express two different budgets.
     */
    private fun client(): OkHttpClient = if (http === DEFAULT_TTS_HTTP) {
        http.newBuilder()
            .readTimeout(idleMs, TimeUnit.MILLISECONDS)
            .connectTimeout(FIRST_AUDIO_MS, TimeUnit.MILLISECONDS)
            .build()
    } else {
        http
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
                // One-shot: OkHttp can re-send a replayable POST (a 503 with Retry-After, or an
                // auth challenge), and a second synthesis request would speak twice.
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

    private inner class StreamedPlayback(
        private val text: String,
        private val voice: String,
        private val apiKey: String,
    ) : Playback {

        private val _state = MutableStateFlow<PlaybackState>(PlaybackState.Buffering)
        override val state: StateFlow<PlaybackState> = _state.asStateFlow()
        private val _level = MutableStateFlow(0f)
        override val level: StateFlow<Float> = _level.asStateFlow()

        /**
         * One lock for three things that must never interleave: `stop()`, every frame written to the
         * sink, and every publication of a terminal state or level. It is **never held across a
         * blocking call** — not a network read, not the sink's retry sleep, not `release()`. That is
         * the whole point: a stopped sentence must go silent immediately even when the audio thread
         * is parked inside a full track.
         */
        private val lock = Any()
        private val tracker = LevelTracker()

        private var stopped = false
        private var released = false
        private var written = 0L

        @Volatile private var terminal = false
        @Volatile private var call: okhttp3.Call? = null
        @Volatile private var sink: AudioSink? = null

        private val worker: Thread = Thread({ run() }, "pocket-agent-tts").apply { isDaemon = true }

        /**
         * The first-audio deadline, enforced on wall-clock time.
         *
         * The HTTP client's read timeout only fires when a read is waiting; a server that dribbles
         * headers slowly, or one that sends a byte every 3 s, never trips it. This watchdog holds the
         * one budget that matters — start of the attempt to the first playable frame — and cancels
         * the call itself, which is also what unblocks a reader parked inside `read`.
         */
        private val deadline: java.util.Timer = java.util.Timer("pocket-agent-tts-deadline", true)

        init {
            deadline.schedule(object : java.util.TimerTask() {
                override fun run() {
                    synchronized(lock) {
                        if (terminal || stopped || written > 0) return
                        call?.cancel()
                    }
                }
            }, firstAudioMs)
            worker.start()
        }

        /**
         * Returns as soon as silence is in effect: it takes [lock] only long enough to set the flag,
         * cancel the call (which breaks any blocked read) and pause+flush the track. There is no join:
         * the worker finishes its own cleanup, and because every write re-checks [stopped] under the
         * same lock, nothing it writes afterwards can reach the device.
         */
        override fun stop() {
            val output = synchronized(lock) {
                if (stopped) return
                stopped = true
                call?.cancel()
                sink
            }
            // pause+flush on its own thread when the sink is mid-write. The sink contract says
            // pauseAndFlush itself must be safe to call while a write is running (AudioTrack's
            // pause/flush are documented thread-safe), and waiting for that write is exactly what a
            // barge-in cannot afford. The separate thread also keeps a badly behaved sink from
            // blocking the caller's UI thread.
            output?.let { sink ->
                val flushed = CountDownLatch(1)
                Thread({
                    runCatching { sink.pauseAndFlush() }
                    flushed.countDown()
                }, "pocket-agent-tts-flush").apply { isDaemon = true }.start()
                // One short wait for the common case, then give up: silence is already requested and
                // the worker cannot write again (the flag is set), so a slow sink only delays the
                // *echo* of silence, not its cause.
                flushed.await(FLUSH_WAIT_MS, TimeUnit.MILLISECONDS)
            }
            publish(PlaybackState.Stopped, level = 0f)
            // The worker releases the sink; stopping must not wait for it.
        }

        /**
         * The single path a terminal state and the level leave through. Whichever of stop / failure /
         * completion arrives first wins, and `Stopped` can never be replaced — a worker that was
         * mid-flight cannot revive a canceled sentence or feed a nonzero level to the waveform.
         */
        private fun publish(next: PlaybackState, level: Float? = null, forceTerminal: Boolean = false) {
            synchronized(lock) {
                if (terminal && !forceTerminal) return
                if (level != null) _level.value = level
                _state.value = next
                if (next.terminal()) terminal = true
            }
        }

        private fun attach(created: AudioSink): Boolean = synchronized(lock) {
            if (stopped) {
                runCatching { created.release() }
                false
            } else {
                sink = created
                true
            }
        }

        private fun release(): Unit = synchronized(lock) {
            if (released) return
            released = true
            val held = sink
            sink = null
            held?.let { runCatching { it.release() } }
            Unit
        }

        private fun run() {
            var failure: PlaybackState.Failed? = null
            try {
                val req = request(apiKey, text, voice)
                val running = client().newCall(req)
                call = running
                if (isStopped()) return
                running.execute().use { response -> stream(response) }
            } catch (e: StartError) {
                failure = PlaybackState.Failed(e.kind, e.code)
            } catch (e: Exception) {
                if (isStopped()) return
                failure = PlaybackState.Failed(classify(e))
            } finally {
                deadline.cancel()
                // The level poller keeps running through the drain (the tail is its busiest window)
                // and exits on its own once the playback reaches a terminal state.
                // Drain only when the stream itself succeeded; a cut stream has nothing to salvage.
                if (!isStopped() && failure == null) {
                    val outcome = drain()
                    if (outcome != DrainOutcome.Complete) {
                        // Audio that never rendered is not a failure the user can hear — but audio
                        // that was cut mid-sentence is. The router reads exactly this distinction.
                        failure = PlaybackState.Failed(
                            if (outcome == DrainOutcome.Cut) TtsErrorKind.Truncated else TtsErrorKind.Unexpected,
                        )
                    }
                }
                // Release before publishing: a collector acting on the terminal state must find the
                // previous native track already gone, so the next sentence starts from a clean queue.
                release()
                if (!isStopped()) {
                    publish(failure ?: PlaybackState.Done, level = 0f)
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
            val created = sinks.create(format.rate)
            if (!attach(created)) return
            created.play()
            startLevelPoller(created)
            pump(body.byteStream(), created, format.rate)
        }

        /**
         * Reads PCM and writes it as it arrives.
         *
         * Three rules here are the difference between a demo and a toy:
         * - a **short** write is retried with the unwritten suffix, never skipped (that would drop
         *   audio mid-sentence while still reporting success);
         * - a **negative** result or `IllegalStateException` is an output failure, never `Done`;
         * - the level is polled from the playback head on its own beat, so a slow body read cannot
         *   leave the waveform stuck at whatever the last write thought it was.
         */
        private fun pump(stream: InputStream, output: AudioSink, rate: Int) {
            val bytes = ByteArray(BYTE_CHUNK)
            val frames = ShortArray(BYTE_CHUNK / 2)
            var pendingLow = -1               // the low byte of a sample split across two reads
            var playing = false
            while (true) {
                val read = stream.read(bytes)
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
                val accepted = writeAll(output, frames, count, rate)
                if (accepted == null) return                 // stopped: silence is already in effect
                if (accepted <= 0) throw OutputStalled        // dead output, not a finish
                written += accepted
                tracker.onWritten(written, pcmLevel(frames, accepted))
                if (!playing) {
                    playing = true
                    publish(PlaybackState.Playing)
                }
            }
        }

        /**
         * The waveform's own beat, independent of reads and writes.
         *
         * Network pacing cannot be the clock here: while a chunk is slowly arriving, the frames already
         * in the track are playing, and a level that only moves on a write would sit flat (or stuck)
         * through exactly the stretch the user is watching. This polls the playback head and stops when
         * the playback is over.
         */
        private fun startLevelPoller(output: AudioSink) {
            val thread = Thread({
                while (!isStopped()) {
                    val head = try {
                        output.playbackHeadFrames()
                    } catch (e: Exception) {
                        return@Thread
                    }
                    synchronized(lock) {
                        if (stopped || terminal) return@Thread
                        _level.value = tracker.levelAt(head)
                    }
                    try {
                        Thread.sleep(LEVEL_POLL_MS)
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return@Thread
                    }
                }
            }, "pocket-agent-tts-level").apply { isDaemon = true }
            thread.start()
            poller = thread
        }

        @Volatile private var poller: Thread? = null

        /**
         * Writes the whole frame buffer, retrying the unwritten suffix. Returns the count accepted, or
         * null when [stop] won — in which case the caller must return without touching the sink again.
         */
        private fun writeAll(output: AudioSink, frames: ShortArray, count: Int, rate: Int): Int? {
            var accepted = 0
            var offset = 0
            while (offset < count) {
                // The stop check and the write are one step: the flag is read under the lock, then the
                // blocking sink call runs *outside* it, so stop() never queues behind a write.
                if (isStopped()) return null
                val chunk = if (offset == 0) frames else frames.copyOfRange(offset, count)
                val result = try {
                    output.write(chunk, count - offset)
                } catch (e: IllegalStateException) {
                    -1
                }
                if (isStopped()) return null
                if (result < 0) return -1
                if (result == 0) {
                    // The sink accepted nothing but is not dead: the track is full. Wait for the head
                    // rather than spinning on the lock.
                    if (!awaitRoom(output, rate)) return accepted.takeIf { it > 0 }
                    continue
                }
                accepted += result
                offset += result
            }
            return accepted
        }

        /** Waits for the playback head to move; false when stopped or nothing is consuming. */
        private fun awaitRoom(output: AudioSink, rate: Int): Boolean {
            val started = System.nanoTime()
            while (true) {
                if (isStopped()) return false
                if ((System.nanoTime() - started) / 1_000_000L > STALL_MS) return false
                try {
                    Thread.sleep(IDLE_POLL_MS)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
        }

        private fun isStopped(): Boolean = synchronized(lock) { stopped }

        /**
         * Waits for the last written frame to render, publishing the level as the head crosses each
         * chunk, and says what actually happened. `Complete` only when the head reached the last
         * written frame; `Cut` when some audio rendered and then stopped; `Silent` when the head never
         * moved at all.
         *
         * Never throws: a sink that fails to answer is a dead output, not a reason to lose the
         * terminal state (the caller would otherwise never learn the sentence ended).
         */
        private fun drain(): DrainOutcome {
            if (written <= 0) return DrainOutcome.Silent
            val output = synchronized(lock) { sink } ?: return DrainOutcome.Silent
            val started = System.nanoTime()
            val deadline = started + DRAIN_MS * 1_000_000L
            val silentDeadline = started + NO_PROGRESS_MS * 1_000_000L
            var head = 0L
            while (!isStopped()) {
                head = try {
                    output.playbackHeadFrames()
                } catch (e: Exception) {
                    return DrainOutcome.Silent
                }
                synchronized(lock) { if (!stopped && !terminal) _level.value = tracker.levelAt(head) }
                if (head >= written) return DrainOutcome.Complete
                val now = System.nanoTime()
                if (now > deadline) break
                // A track still at frame 0 after the no-progress window is not consuming our frames at
                // all (no audio route, or a device that refused to start). Reaching the window is what
                // makes it silence — checking `head == 0` immediately would call every sentence silent
                // before its first poll had a chance to see anything play.
                if (now > silentDeadline) break
                try {
                    Thread.sleep(DRAIN_POLL_MS)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            return if (head > 0) DrainOutcome.Cut else DrainOutcome.Silent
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
         * After the headers: a stall before any frame is the first-audio deadline (nothing was
         * heard), a stall after frames went out is a cut sentence.
         */
        private fun classify(e: Exception): TtsErrorKind = when {
            // The watchdog cancelled the call before any frame was playable: that is the budget, not
            // a network fault, and the router treats the two the same only by accident.
            written <= 0 && deadlineExpired() -> TtsErrorKind.FirstByteTimeout
            written > 0 -> TtsErrorKind.Truncated
            e is InterruptedIOException -> TtsErrorKind.FirstByteTimeout
            e is IOException -> TtsErrorKind.Network
            else -> TtsErrorKind.Unexpected
        }

        /** True when the watchdog (not the network) is why a read ended. */
        private fun deadlineExpired(): Boolean = System.nanoTime() >= startedAt + firstAudioMs * 1_000_000L

        private val startedAt = System.nanoTime()
    }

    companion object {
        const val DEFAULT_VOICE = "stella"

        /** The first-byte budget: 4 s (the measured first packet was 1.22 s). */
        const val FIRST_AUDIO_MS = 4_000L

        /** Between chunks once audio is flowing: generous, because generation pauses mid-sentence. */
        const val IDLE_MS = 4_000L

        /** 1920 bytes = 40 ms at 24 kHz: small enough that stop lands inside one chunk. */
        private const val BYTE_CHUNK = 1920
        /** Long enough for any real queue to empty; past this the device is not consuming. */
        private const val DRAIN_MS = 3_000L
        private const val DRAIN_POLL_MS = 20L
        /**
         * Past this with a motionless playback head, the output is not playing our frames.
         *
         * One second, not 250 ms: a track's head does not move until its first buffer has been
         * consumed, and on a cold route that can take a few hundred ms. Too short a window would
         * declare a working sentence silent right as it starts.
         */
        private const val NO_PROGRESS_MS = 1_000L

        /** How long a full track may accept nothing before a write gives up. */
        private const val STALL_MS = 1_000L

        /** How often a full track is retried; short enough that stop is never far behind. */
        private const val IDLE_POLL_MS = 5L

        /** 30 fps: the waveform reads as motion, and the poll costs nothing measurable. */
        private const val LEVEL_POLL_MS = 33L

        /** How long `stop()` waits for the flush to be *observably* done, then returns anyway. */
        private const val FLUSH_WAIT_MS = 100L
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}

/**
 * The streaming client: no transport retry (a retried POST would speak twice), and the read timeout
 * *is* the first-byte budget — a stream stalled that long has stopped being a stream.
 */
internal val DEFAULT_TTS_HTTP: OkHttpClient = OkHttpClient.Builder()
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .connectTimeout(DeepSeekTts.FIRST_AUDIO_MS, TimeUnit.MILLISECONDS)
    .readTimeout(DeepSeekTts.IDLE_MS, TimeUnit.MILLISECONDS)
    .writeTimeout(DeepSeekTts.FIRST_AUDIO_MS, TimeUnit.MILLISECONDS)
    .build()
