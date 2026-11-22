package dev.pocketagent.voice

import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * The cloud speech engines. One class, two shapes:
 * - DeepSeek: `POST {base}/v1/tools/asr`, a single `file` part, Bearer key, **no model field**, and
 *   the reply is `{request_id, text, duration_ms}`.
 * - OpenAI-compatible (OpenAI, Groq, SiliconFlow, any Whisper-style server):
 *   `POST {base}/v1/audio/transcriptions` with `file` + `model` + `response_format=json`.
 *
 * Everything is bounded before it leaves the phone: 120 s of audio and 8 MiB of WAV (the service
 * limits), one 15 s budget across at most two attempts (429/5xx only). The key lives in a request
 * header and appears in no message, log or exception this class creates.
 */
class CloudAsr(
    provider: String,
    baseUrl: String,
    private val model: String? = null,
    private val key: () -> dev.pocketagent.secrets.SpeechCredential?,
    private val http: OkHttpClient = DEFAULT_CLOUD_HTTP,
    private val timeoutMs: Long = TIMEOUT_MS,
) : AsrEngine {

    private val spec: AsrProviderSpec = AsrProviders.spec(provider)
    private val endpoint: String = AsrProviders.endpoint(spec, baseUrl)

    override suspend fun transcribe(pcm: ShortArray): AsrResult {
        val started = System.nanoTime()
        if (AsrLimits.tooLong(pcm)) throw AsrError.TooLong
        if (pcm.isEmpty()) return AsrResult("", AsrEngineKind.Cloud(spec.id), 0)
        val wav = Wav.encode(pcm)
        if (AsrLimits.tooLarge(wav.size)) throw AsrError.TooLong
        val apiKey = key()?.value?.takeIf { it.isNotBlank() } ?: throw AsrError.NotConfigured

        val deadline = started + timeoutMs * 1_000_000L
        var attempt = 0
        while (true) {
            attempt++
            val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
            if (remainingMs <= 0L) throw AsrError.Timeout
            val reply = execute(request(apiKey, wav), remainingMs)
            if (retryable(reply.code) && attempt < MAX_ATTEMPTS) {
                val delay = retryDelayMs(reply)
                if ((deadline - System.nanoTime()) / 1_000_000L <= delay) throw AsrError.Timeout
                kotlinx.coroutines.delay(delay)
                continue
            }
            val text = parseText(reply)
            return AsrResult(text, AsrEngineKind.Cloud(spec.id), (System.nanoTime() - started) / 1_000_000L)
        }
    }

    private fun request(apiKey: String, wav: ByteArray): Request {
        val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", FILE_NAME, wav.toRequestBody(WAV_MEDIA))
        if (spec.flavor == AsrFlavor.OpenAiCompatible) {
            multipart.addFormDataPart("model", model?.takeIf { it.isNotBlank() } ?: spec.defaultModel ?: "whisper-1")
            multipart.addFormDataPart("response_format", "json")
        }
        return try {
            Request.Builder()
                .url(endpoint)
                .header("Authorization", "Bearer $apiKey")
                .post(multipart.build())
                .build()
        } catch (e: IllegalArgumentException) {
            // OkHttp refuses a header value with control/non-ASCII bytes and quotes the value; a key
            // like that can only be a storage accident, so report it as "key rejected", never its text.
            throw AsrError.BadKey
        }
    }

    private fun retryable(code: Int): Boolean = code == 429 || code in 500..599

    private fun retryDelayMs(reply: Reply): Long {
        val raw = reply.retryAfter?.trim()
        val seconds = if (raw != null && raw.isNotEmpty() && raw.all { it in '0'..'9' }) raw.toLongOrNull() else null
        return seconds?.coerceAtMost(2)?.times(1000) ?: 400L
    }

    /** 200 -> text; 401/403 -> BadKey; 413 -> TooLong; anything else -> Unexpected(code). */
    private fun parseText(reply: Reply): String {
        when {
            reply.code in 200..299 -> Unit
            reply.code == 401 || reply.code == 403 -> throw AsrError.BadKey
            reply.code == 413 -> throw AsrError.TooLong
            else -> throw AsrError.Unexpected(reply.code)
        }
        val root = try {
            JSONObject(reply.body)
        } catch (e: Exception) {
            throw AsrError.Unexpected(reply.code)
        }
        return when (val text = root.opt("text")) {
            is String -> text
            // Some Whisper servers answer {"segments":[...]} when response_format is ignored;
            // that is a shape we did not ask for, so it is an unexpected protocol answer.
            else -> throw AsrError.Unexpected(reply.code)
        }
    }

    private class Reply(val code: Int, val body: String, val retryAfter: String?)

    private suspend fun execute(request: Request, timeoutMs: Long): Reply =
        suspendCancellableCoroutine { continuation ->
            val call = http.newCall(request)
            call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!continuation.isActive) return
                    continuation.resumeWithException(
                        when {
                            e is InterruptedIOException -> AsrError.Timeout
                            else -> AsrError.Network
                        },
                    )
                }

                override fun onResponse(call: Call, response: Response) {
                    val reply = try {
                        response.use {
                            Reply(it.code, readCapped(it), it.header("Retry-After"))
                        }
                    } catch (e: Exception) {
                        // The body was being read when it failed: a deadline shows up here, not in
                        // onFailure, because the call had already answered with headers.
                        if (continuation.isActive) {
                            continuation.resumeWithException(
                                if (e is InterruptedIOException) AsrError.Timeout else AsrError.Network,
                            )
                        }
                        return
                    }
                    if (continuation.isActive) continuation.resume(reply)
                }
            })
        }

    /** A transcript is small; the cap keeps a broken server from filling memory. */
    private fun readCapped(response: Response): String {
        val body = response.body ?: return ""
        val source = body.source()
        val sink = Buffer()
        var total = 0L
        while (total < MAX_BODY_BYTES) {
            val read = source.read(sink, MAX_BODY_BYTES - total)
            if (read == -1L) break
            total += read
        }
        return sink.readUtf8()
    }

    private companion object {
        const val TIMEOUT_MS = 15_000L
        const val MAX_ATTEMPTS = 2
        const val MAX_BODY_BYTES = 1L * 1024 * 1024
        const val FILE_NAME = "audio.wav"
        val WAV_MEDIA = "audio/wav".toMediaType()
    }
}

/** Cloud calls: no transport retries of its own (CloudAsr owns the one allowed retry), 15 s budget. */
internal val DEFAULT_CLOUD_HTTP: OkHttpClient = OkHttpClient.Builder()
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .connectTimeout(0, TimeUnit.MILLISECONDS)
    .readTimeout(0, TimeUnit.MILLISECONDS)
    .writeTimeout(0, TimeUnit.MILLISECONDS)
    .build()
