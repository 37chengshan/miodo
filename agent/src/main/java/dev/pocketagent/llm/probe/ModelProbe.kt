package dev.pocketagent.llm.probe

import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.ProviderClients
import dev.pocketagent.llm.http.WireRequestSpec
import dev.pocketagent.llm.http.isTlsFailure
import dev.pocketagent.model.ApiFlavor
import dev.pocketagent.model.ProviderSpec
import dev.pocketagent.model.Providers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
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

/** Outcome of one real round-trip with the values currently typed into the settings form. */
sealed interface TestResult {
    /** The provider answered; [latencyMs] is the whole round-trip. */
    data class Ok(val latencyMs: Long) : TestResult

    /** 401/403, or a provider that reports a bad key with 400. */
    data object BadKey : TestResult

    /** Wrong base URL or unknown model (404, or a 400 that is not about the key). */
    data object NotFound : TestResult

    data object RateLimited : TestResult
    data object Network : TestResult
    data object Timeout : TestResult
    data object Tls : TestResult

    /** Everything else, including 5xx: show the code, never the body. */
    data class Unexpected(val code: Int) : TestResult
}

/**
 * The two calls the settings page makes: list the provider's models, and prove that
 * provider + base URL + model + key actually work by sending one minimal conversation.
 *
 * Both use the caller's values, never the saved ones, and both are plain suspend functions with no
 * Compose dependency. Nothing here logs or returns the key; [LlmError.Http.body] is provider text
 * and may be shown trimmed, but never contains our key (it travels in a request header).
 */
class ModelProbe(private val http: OkHttpClient = DEFAULT_PROBE_CLIENT) {

    /**
     * `GET /v1/models` (OpenAI-compatible and Anthropic) or `GET /v1beta/models` (Gemini). A non-2xx
     * becomes a failed [Result] holding [LlmError.Http]; a bad body, [LlmError.Malformed].
     */
    suspend fun listModels(provider: String, baseUrl: String, key: String): Result<List<String>> = try {
        if (!Providers.isUsable(baseUrl)) throw LlmError.Malformed("the base URL is not a usable http(s) address")
        val spec = Providers.spec(provider)
        val base = Providers.normalize(spec, baseUrl)
        val path = when (spec.flavor) {
            ApiFlavor.OpenAi -> "models"
            ApiFlavor.Anthropic -> "v1/models"
            ApiFlavor.Gemini -> "v1beta/models"
        }
        val url = "${if (base.endsWith('/')) base else "$base/"}$path".toHttpUrl()
        val request = try {
            val builder = Request.Builder().url(url).get()
            ProviderClients.requestSpec(spec, key).applyHeaders(builder)
            builder.build()
        } catch (e: IllegalArgumentException) {
            // A header value OkHttp refuses (a key with a newline or non-ASCII bytes) throws with the
            // value inside the message; convert it here so the key can never surface.
            throw LlmError.Malformed("the request headers are not valid")
        }
        val reply = roundTrip(request)
        if (reply.status !in 200..299) throw LlmError.Http(reply.status, reply.body.take(2000), 1)
        Result.success(parseModelIds(spec, reply.body))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    /** Sends one minimal non-stream chat with the form's values and classifies the outcome. */
    suspend fun testConnection(provider: String, baseUrl: String, model: String, key: String): TestResult {
        if (!Providers.isUsable(baseUrl)) return TestResult.NotFound
        val spec = Providers.spec(provider)
        val normalizedBase = Providers.normalize(spec, baseUrl)
        val normalizedModel = Providers.normalizeModel(spec, model)
        val protocol = ProviderClients.requestSpec(spec, key)
        val probe = ChatRequest(
            model = normalizedModel,
            messages = listOf(
                Message.System("You are a connectivity check. Reply with one word."),
                Message.User(listOf(Part.Text("ping"))),
            ),
            tools = emptyList(),
            stream = false,
            timeoutMs = PROBE_TIMEOUT_MS,
        )
        val url = runCatching {
            "${if (normalizedBase.endsWith('/')) normalizedBase else "$normalizedBase/"}" +
                protocol.endpointPath(normalizedModel)
        }.getOrNull()?.let { runCatching { it.toHttpUrl() }.getOrNull() } ?: return TestResult.NotFound
        val first = try {
            request(url, protocol, probe)
        } catch (e: IllegalArgumentException) {
            // Same reason as listModels: never let a refused header carry the key outwards.
            return TestResult.Unexpected(0)
        }
        return try {
            var reply = roundTrip(first)
            if (spec.flavor == ApiFlavor.OpenAi && needsCompletionTokenRetry(reply)) {
                // Reasoning models (o-series, gpt-5) reject `max_tokens` with a 400 that names
                // `max_completion_tokens`. That 400 is about our own parameter, not the URL or the
                // model, so send the same minimal conversation again with the field they accept.
                val retry = ProviderClients.requestSpec(
                    spec,
                    key,
                    tokenLimitParam = ProviderClients.MAX_COMPLETION_TOKENS,
                )
                reply = roundTrip(request(url, retry, probe))
            }
            classify(reply)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            when {
                e is InterruptedIOException -> TestResult.Timeout
                isTlsFailure(e) -> TestResult.Tls
                else -> TestResult.Network
            }
        } catch (e: IllegalArgumentException) {
            // The retry rebuilds the request; a refused header must not escape with the key in it.
            TestResult.Unexpected(0)
        }
    }

    private fun request(url: HttpUrl, protocol: WireRequestSpec, body: ChatRequest): Request {
        val builder = Request.Builder().url(url).post(protocol.encode(body).toRequestBody(JSON))
        protocol.applyHeaders(builder)
        return builder.build()
    }

    /** The 400 OpenAI returns for `max_tokens` on a model that only takes `max_completion_tokens`. */
    private fun needsCompletionTokenRetry(reply: Reply): Boolean {
        if (reply.status != 400) return false
        val body = reply.body.lowercase()
        return "max_tokens" in body || "max_completion_tokens" in body
    }

    private fun classify(reply: Reply): TestResult = when {
        reply.status in 200..299 -> TestResult.Ok(reply.latencyMs)
        reply.status == 401 || reply.status == 403 -> TestResult.BadKey
        reply.status == 429 -> TestResult.RateLimited
        reply.status == 404 -> TestResult.NotFound
        reply.status == 400 -> if (looksLikeBadKey(reply.body)) TestResult.BadKey else TestResult.NotFound
        else -> TestResult.Unexpected(reply.status)
    }

    /** Gemini reports an invalid key as 400 `API_KEY_INVALID`; some proxies do the same. */
    private fun looksLikeBadKey(body: String): Boolean {
        val lower = body.lowercase()
        return "api_key_invalid" in lower || "api key not valid" in lower || "invalid api key" in lower ||
            "incorrect api key" in lower
    }

    private fun parseModelIds(spec: ProviderSpec, body: String): List<String> {
        val root = try {
            JSONObject(body)
        } catch (e: Exception) {
            throw LlmError.Malformed("model list is not a JSON object")
        }
        val ids = LinkedHashSet<String>()
        val list = root.optJSONArray(if (spec.flavor == ApiFlavor.Gemini) "models" else "data")
            ?: return emptyList()
        for (index in 0 until list.length()) {
            val item = list.optJSONObject(index) ?: continue
            when (spec.flavor) {
                ApiFlavor.Gemini -> {
                    val name = item.optString("name").removePrefix("models/")
                    if (name.isEmpty()) continue
                    val methods = item.optJSONArray("supportedGenerationMethods")
                    val canGenerate = methods == null || (0 until methods.length()).any { methods.optString(it) == "generateContent" }
                    if (canGenerate) ids.add(name)
                }

                else -> {
                    val id = item.optString("id")
                    if (id.isNotEmpty()) ids.add(id)
                }
            }
        }
        return ids.toList()
    }

    private class Reply(val status: Int, val body: String, val latencyMs: Long)

    private suspend fun roundTrip(request: Request): Reply = suspendCancellableCoroutine { continuation ->
        val call = http.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        val started = System.nanoTime()
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                val reply = try {
                    response.use {
                        Reply(it.code, readCapped(it), (System.nanoTime() - started) / 1_000_000)
                    }
                } catch (e: Exception) {
                    continuation.resumeWithException(if (e is IOException) e else IOException(e))
                    return
                }
                continuation.resume(reply)
            }
        })
    }

    /** Model lists are small; the cap keeps a hostile or broken server from filling memory. */
    private fun readCapped(response: Response): String {
        val body = response.body ?: return ""
        val source = body.source()
        val sink = Buffer()
        var total = 0L
        while (total < MAX_PROBE_BODY_BYTES) {
            val read = source.read(sink, MAX_PROBE_BODY_BYTES - total)
            if (read == -1L) break
            total += read
        }
        return sink.readUtf8()
    }

    private companion object {
        const val MAX_PROBE_BODY_BYTES = 2L * 1024 * 1024
        const val PROBE_TIMEOUT_MS = 20_000L
        val JSON = "application/json".toMediaType()
    }
}

/** A settings-screen probe never needs the whole-call budget a plan gets. */
private val DEFAULT_PROBE_CLIENT: OkHttpClient = OkHttpClient.Builder()
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(20, TimeUnit.SECONDS)
    .writeTimeout(20, TimeUnit.SECONDS)
    .callTimeout(25, TimeUnit.SECONDS)
    .build()
