package dev.pocketagent.voice

import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import dev.pocketagent.model.Providers

/** The exact URL a TTS request is POSTed to; accepts a pasted endpoint as well as a base URL. */
object TtsEndpoint {

    /** No endpoint, exactly one version segment — the same normalization the chat and ASR pages use. */
    fun base(raw: String?): String = Providers.normalize(Providers.deepSeek, strip(raw))

    fun url(raw: String?): String = base(raw) + "/tools/tts"

    private fun strip(raw: String?): String {
        val text = raw.orEmpty().trim()
        val tail = ENDPOINT_TAILS.firstOrNull { text.endsWith(it, ignoreCase = true) } ?: return text
        return text.dropLast(tail.length)
    }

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
            if (media != "audio/pcm" && media != "audio/l16" && media != "audio/raw") return null
            var format = PcmFormat()
            for (part in parts.drop(1)) {
                val name = part.substringBefore('=').trim().lowercase()
                val value = part.substringAfter('=', "").trim().trim('"').lowercase()
                when (name) {
                    "rate", "samplerate", "sample-rate" -> value.toIntOrNull()?.let { format = format.copy(rate = it) }
                    "channels" -> value.toIntOrNull()?.let { format = format.copy(channels = it) }
                    "bits", "bit-depth" -> value.toIntOrNull()?.let { format = format.copy(bits = it) }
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
) : TtsEngine {

    override fun speak(text: String, voice: String?): Playback {
        val body = text.trim()
        if (body.isEmpty()) return FixedPlayback(PlaybackState.Done)
        val apiKey = runCatching { key() }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: return FixedPlayback(PlaybackState.Failed(TtsErrorKind.NoKey))
        val named = voice?.takeIf { it.isNotBlank() } ?: defaultVoice
        return StreamedPlayback(body, named, apiKey)
    }

    private fun request(apiKey: String, text: String, voice: String): Request {
        val json = JSONObject()
            .put("text", text)
            .put("voice_id", voice)
            .put("format", "pcm")
        return try {
            Request.Builder()
                .url(TtsEndpoint.url(baseUrl))
                .header("Authorization", "Bearer $apiKey")
                .post(json.toString().toRequestBody(JSON_MEDIA))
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

    private inner class StreamedPlayback(
        private val text: String,
        private val voice: String,
        private val apiKey: String,
    ) : Playback {

        private val _state = MutableStateFlow<PlaybackState>(PlaybackState.Buffering)
        override val state: StateFlow<PlaybackState> = _state.asStateFlow()
        private val _level = MutableStateFlow(0f)
        override val level: StateFlow<Float> = _level.asStateFlow()

        private val writeLock = Any()
        private val tracker = LevelTracker()

        @Volatile private var stopped = false
        @Volatile private var call: okhttp3.Call? = null
        @Volatile private var sink: AudioSink? = null
        private var released = false
        private var written = 0L

        private val worker: Thread = Thread({ run() }, "pocket-agent-tts").apply { isDaemon = true }

        init {
            worker.start()
        }

        override fun stop() {
            synchronized(writeLock) {
                if (stopped) return
                stopped = true
                call?.cancel()
                sink?.let { runCatching { it.pauseAndFlush() } }
            }
            _level.value = 0f
            _state.value = PlaybackState.Stopped
            // The worker holds no lock we need (it either sees the flag or is blocked in a read the
            // cancel just broke); a short join lets the caller start the next sentence immediately.
            runCatching { worker.join(STOP_JOIN_MS) }
            release()
        }

        private fun attach(created: AudioSink): Boolean = synchronized(writeLock) {
            if (stopped) {
                runCatching { created.release() }
                false
            } else {
                sink = created
                true
            }
        }

        private fun release() = synchronized(writeLock) {
            if (released) return
            released = true
            sink?.let { runCatching { it.release() } }
            sink = null
        }

        private fun run() {
            var failure: PlaybackState.Failed? = null
            try {
                val req = request(apiKey, text, voice)
                val running = http.newCall(req)
                call = running
                if (stopped) return
                running.execute().use { response -> stream(response) }
            } catch (e: StartError) {
                failure = PlaybackState.Failed(e.kind, e.code)
            } catch (e: Exception) {
                if (!stopped) failure = PlaybackState.Failed(classify(e))
            } finally {
                if (!stopped) drain()
                _level.value = 0f
                if (!stopped) {
                    _state.value = failure ?: PlaybackState.Done
                }
                release()
            }
        }

        private fun stream(response: Response) {
            val problem = statusError(response.code)
            if (problem != null) throw StartError(problem, response.code)
            if (response.code !in 200..299) throw StartError(TtsErrorKind.Unexpected, response.code)
            val format = PcmFormat.parse(response.header("Content-Type"))
                ?: throw StartError(TtsErrorKind.Unexpected, response.code)
            if (!format.usable()) throw StartError(TtsErrorKind.Unexpected, response.code)
            val body = response.body ?: throw StartError(TtsErrorKind.Unexpected, response.code)
            val created = sinks.create(format.rate)
            if (!attach(created)) return
            created.play()
            pump(body.byteStream(), created)
        }

        /** Reads PCM and writes it as it arrives, publishing the rendered level as it goes. */
        private fun pump(stream: InputStream, output: AudioSink) {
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
                    frames[count++] = ((pendingLow or ((bytes[0].toInt() and 0xFF) shl 8))).toShort()
                    pendingLow = -1
                    index = 1
                }
                while (index + 1 < read) {
                    frames[count++] = ((bytes[index].toInt() and 0xFF) or ((bytes[index + 1].toInt() and 0xFF) shl 8)).toShort()
                    index += 2
                }
                if (index < read) pendingLow = bytes[index].toInt() and 0xFF
                if (count == 0) continue
                val accepted = write(output, frames, count) ?: return
                if (accepted <= 0) {
                    // The output stopped taking audio (a dead track or a route that vanished). The
                    // sentence cannot continue, so it is a failure, not a finish.
                    throw OutputStalled
                }
                written += accepted
                tracker.onWritten(written, pcmLevel(frames, accepted))
                if (!playing) {
                    playing = true
                    _state.value = PlaybackState.Playing
                }
                _level.value = tracker.levelAt(output.playbackHeadFrames())
            }
        }

        /** Writes under the stop lock; null means stop won and the caller must return immediately. */
        private fun write(output: AudioSink, frames: ShortArray, count: Int): Int? = synchronized(writeLock) {
            if (stopped) {
                null
            } else {
                try {
                    val accepted = output.write(frames, count)
                    if (accepted < 0) null else accepted
                } catch (e: IllegalStateException) {
                    // The track died under us (route change, revoked output): stop writing, report cut.
                    null
                }
            }
        }

        /**
         * Waits for the last written frame to render, publishing the level as the head crosses each
         * chunk: the tail of a sentence is where the waveform matters most (that is the moment the
         * user decides whether the cat is still talking).
         */
        private fun drain() {
            if (written <= 0) return
            val output = sink ?: return
            val started = System.nanoTime()
            val deadline = started + DRAIN_MS * 1_000_000L
            var moved = false
            while (!stopped) {
                val head = output.playbackHeadFrames()
                if (head > 0) moved = true
                _level.value = tracker.levelAt(head)
                if (head >= written || System.nanoTime() > deadline) break
                // A track that has rendered nothing after this long is not consuming our frames at
                // all (no audio route, or a device that refused to start). Waiting 3 s would just
                // make the cat look like it is still talking.
                if (!moved && (System.nanoTime() - started) / 1_000_000L > NO_PROGRESS_MS) break
                try {
                    Thread.sleep(DRAIN_POLL_MS)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            _level.value = 0f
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
         * After the headers: a stall before any frame is the first-byte budget (nothing was heard),
         * a stall after frames went out is a cut sentence ([TtsErrorKind.Truncated], never replayed).
         */
        private fun classify(e: Exception): TtsErrorKind = when {
            // The speaker itself stopped taking audio. If words were already out, the sentence is
            // cut (Truncated: reported, never replayed); if not, nothing was heard at all.
            e === OutputStalled -> if (written > 0) TtsErrorKind.Truncated else TtsErrorKind.Unexpected
            written > 0 -> TtsErrorKind.Truncated
            e is InterruptedIOException -> TtsErrorKind.FirstByteTimeout
            e is IOException -> TtsErrorKind.Network
            else -> TtsErrorKind.Unexpected
        }
    }

    companion object {
        const val DEFAULT_VOICE = "stella"

        /** The first-byte budget: 4 s (the measured first packet was 1.22 s). */
        const val FIRST_BYTE_MS = 4_000L

        /** 1920 bytes = 40 ms at 24 kHz: small enough that stop lands inside one chunk. */
        private const val BYTE_CHUNK = 1920
        /** Long enough for any real queue to empty; past this the device is not consuming. */
        private const val DRAIN_MS = 3_000L
        private const val DRAIN_POLL_MS = 20L
        /** Past this with a motionless playback head, the output is not playing our frames. */
        private const val NO_PROGRESS_MS = 250L
        private const val STOP_JOIN_MS = 500L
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
    .connectTimeout(DeepSeekTts.FIRST_BYTE_MS, TimeUnit.MILLISECONDS)
    .readTimeout(DeepSeekTts.FIRST_BYTE_MS, TimeUnit.MILLISECONDS)
    .writeTimeout(DeepSeekTts.FIRST_BYTE_MS, TimeUnit.MILLISECONDS)
    .build()
