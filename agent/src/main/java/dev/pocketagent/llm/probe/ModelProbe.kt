package dev.pocketagent.llm.probe

import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.ProviderClients
import dev.pocketagent.llm.gemini.validGeminiModelId
import dev.pocketagent.llm.http.WireRequestSpec
import dev.pocketagent.llm.http.isTlsFailure
import dev.pocketagent.llm.http.redactSecret
import dev.pocketagent.model.ApiFlavor
import dev.pocketagent.model.CachedModel
import dev.pocketagent.model.optStringList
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

    /** 402: the key works but the account has no credit left. */
    data object NoCredit : TestResult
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
/**
 * The checkpoint between the settings page's string and the wire: a probe may only carry a planning credential,
 * and this is the one place a string becomes one. The settings page hands over the value it read from the chat
 * slot (or what the owner just typed), which is exactly the slot a probe is allowed to use.
 */
private fun plannerCredential(key: String): dev.pocketagent.secrets.PlannerCredential =
    dev.pocketagent.secrets.PlannerCredential(key)

class ModelProbe(http: OkHttpClient = DEFAULT_PROBE_CLIENT) {

    /**
     * The caller may inject its own client (timeouts, interceptors); redirects are still refused, so
     * a 3xx can never turn a probe into a request to another host, and prove nothing about the URL
     * the user typed.
     */
    private val http: OkHttpClient = http.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    /**
     * `GET /v1/models` (OpenAI-compatible and Anthropic) or `GET /v1beta/models` (Gemini). A non-2xx
     * becomes a failed [Result] holding [LlmError.Http]; a bad body, [LlmError.Malformed].
     */
    suspend fun listModels(provider: String, baseUrl: String, key: String): Result<List<String>> =
        listModelDetails(provider, baseUrl, key).map { models -> models.map { it.id } }

    /**
     * The same request as [listModels], keeping the capability hints each list entry carries: context window,
     * whether the model accepts a picture or can call tools, and the vendor's own reasoning vocabulary.
     *
     * A field the provider does not disclose stays null — "not said" is never the same answer as "unsupported", and
     * a settings page that guessed would offer a reasoning level the model rejects.
     */
    suspend fun listModelDetails(provider: String, baseUrl: String, key: String): Result<List<CachedModel>> = try {
        if (!Providers.isUsable(baseUrl)) throw LlmError.Malformed("the base URL is not a usable http(s) address")
        val spec = Providers.spec(provider)
        val base = Providers.normalize(spec, baseUrl)
        if (key.isNotBlank() && !Providers.isCredentialSafe(base)) {
            throw LlmError.Malformed("a credential is not allowed on this transport")
        }
        // A probe is a planning-shaped request: it takes the planning credential, never a speech one.
        val protocol = ProviderClients.requestSpec(spec, plannerCredential(key))
        val models = LinkedHashMap<String, CachedModel>()
        var token: String? = null
        var pages = 0
        while (true) {
            val url = pageUrl(spec, base, token)
            if (!Providers.endpointWithinBase(base, url.toString())) {
                throw LlmError.Malformed("the model list endpoint leaves the configured base path")
            }
            val request = try {
                val builder = Request.Builder().url(url).get()
                protocol.applyHeaders(builder)
                builder.build()
            } catch (e: IllegalArgumentException) {
                // A header value OkHttp refuses (a key with a newline or non-ASCII bytes) throws with
                // the value inside the message; convert it here so the key can never surface.
                throw LlmError.Malformed("the request headers are not valid")
            }
            val reply = try {
                roundTrip(request)
            } catch (e: IOException) {
                // OkHttp messages can quote a server's status line, which may echo the key. Keep the
                // type (the settings page classifies by it) but not the text or the cause.
                throw sanitized(e)
            }
            if (reply.status !in 200..299) {
                // Redact the *whole* body first: shortening first would keep a key prefix that no
                // exact replacement can find.
                throw LlmError.Http(reply.status, redactSecret(reply.body, key).take(4000), 1)
            }
            val page = parseModelPage(spec, reply.body, key)
            page.models.forEach { models.putIfAbsent(it.id, it) }
            token = page.nextToken
            pages++
            // Anthropic pages with has_more/last_id, Gemini with nextPageToken; a missing, repeated or
            // endless token stops the loop instead of hammering the provider.
            if (token == null || pages >= MAX_PAGES) break
        }
        Result.success(models.values.toList())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    /**
     * A transport failure with the same family (the settings page branches on it) but none of the
     * original text or cause, which can quote the key back.
     */
    private fun sanitized(error: IOException): IOException = when (error) {
        is java.net.SocketTimeoutException -> java.net.SocketTimeoutException("model list timed out")
        is InterruptedIOException -> InterruptedIOException("model list timed out")
        is javax.net.ssl.SSLException -> javax.net.ssl.SSLException("model list tls failure")
        else -> IOException("model list network failure")
    }

    /** One page: its models and the token that asks for the next one (null when this was the last). */
    private class ModelPage(val models: List<CachedModel>, val nextToken: String?)

    private fun pageUrl(spec: ProviderSpec, base: String, token: String?): HttpUrl {
        val path = when (spec.flavor) {
            ApiFlavor.OpenAi -> "models"
            ApiFlavor.Anthropic -> "v1/models"
            ApiFlavor.Gemini -> "v1beta/models"
        }
        val builder = "${if (base.endsWith('/')) base else "$base/"}$path".toHttpUrl().newBuilder()
        if (token != null) {
            builder.addQueryParameter(if (spec.flavor == ApiFlavor.Gemini) "pageToken" else "after_id", token)
        }
        return builder.build()
    }

    /** Sends one minimal non-stream chat with the form's values and classifies the outcome. */
    suspend fun testConnection(provider: String, baseUrl: String, model: String, key: String): TestResult {
        if (!Providers.isUsable(baseUrl)) return TestResult.NotFound
        val spec = Providers.spec(provider)
        val normalizedBase = Providers.normalize(spec, baseUrl)
        if (key.isNotBlank() && !Providers.isCredentialSafe(normalizedBase)) return TestResult.Unexpected(0)
        val normalizedModel = Providers.normalizeModel(spec, model)
        // The probe sends the production shape (streaming for the providers that stream, so a server
        // that rejects `stream_options` fails here rather than on the first plan). The reply is read
        // as one document either way: a 2xx SSE body still starts with "data:", which never parses
        // as the JSON envelope the settings page requires.
        val streaming = ProviderClients.supportsStreaming(
            dev.pocketagent.model.ModelSettings(spec.id, normalizedBase, normalizedModel),
        )
        val protocol = ProviderClients.requestSpec(spec, plannerCredential(key), stream = streaming, baseUrl = normalizedBase)
        val probe = ChatRequest(
            model = normalizedModel,
            messages = listOf(
                Message.System("You are a connectivity check. Reply with one word."),
                Message.User(listOf(Part.Text("ping"))),
            ),
            tools = emptyList(),
            stream = streaming,
            timeoutMs = PROBE_TIMEOUT_MS,
        )
        val url = runCatching {
            "${if (normalizedBase.endsWith('/')) normalizedBase else "$normalizedBase/"}" +
                protocol.endpointPath(normalizedModel)
        }.getOrNull()?.let { runCatching { it.toHttpUrl() }.getOrNull() } ?: return TestResult.NotFound
        if (!Providers.endpointWithinBase(normalizedBase, url.toString())) return TestResult.NotFound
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
                    plannerCredential(key),
                    tokenLimitParam = ProviderClients.MAX_COMPLETION_TOKENS,
                    stream = streaming,
                    baseUrl = normalizedBase,
                )
                reply = roundTrip(request(url, retry, probe))
            }
            classify(reply, spec)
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

    private fun classify(reply: Reply, spec: ProviderSpec): TestResult = when {
        // A 2xx only proves the endpoint works when the body is the shape we asked for: an HTML
        // landing page, a 204, or a 200 carrying an "error" object is a working HTTP connection
        // that this provider/model/key cannot use.
        reply.status in 200..299 ->
            if (validReply(spec, reply.body)) TestResult.Ok(reply.latencyMs) else TestResult.Unexpected(reply.status)
        reply.status == 401 || reply.status == 403 -> TestResult.BadKey
        reply.status == 429 -> TestResult.RateLimited
        reply.status == 402 -> TestResult.NoCredit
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

    /**
     * One page of the provider's list, with **our** credential removed from every text field before it can be cached.
     *
     * A successful list is remote content: a gateway that reflects the Authorization header into a model id, a
     * display name or a capability word must not be able to put the key into the unencrypted provider state, the
     * settings page or a usage row. The id is redacted too — a model whose name is our key is not one a task can
     * call, and keeping it would move the credential out of [dev.pocketagent.secrets.SecretStore]; the fake name
     * that remains is visibly safe. The error path has always done this; the success path needs the same rule.
     */
    private fun parseModelPage(spec: ProviderSpec, body: String, key: String): ModelPage {
        val root = try {
            JSONObject(body)
        } catch (e: Exception) {
            throw LlmError.Malformed("model list is not a JSON object")
        }
        val models = ArrayList<CachedModel>()
        val list = root.optJSONArray(if (spec.flavor == ApiFlavor.Gemini) "models" else "data")
        if (list != null) {
            for (index in 0 until list.length()) {
                val item = list.optJSONObject(index) ?: continue
                val model = when (spec.flavor) {
                    ApiFlavor.Gemini -> geminiModel(item)
                    else -> openAiModel(item)
                }
                if (model != null) models.add(model.redacted(key))
            }
        }
        // A pagination token is sent back as a query parameter: if the provider filled it with our key, the next
        // request would carry the credential in a URL. Redaction makes that page fail rather than echo it.
        return ModelPage(models, nextToken(spec, root)?.let { redactSecret(it, key) })
    }

    /** This list entry with the request's credential removed from every string the provider supplied. */
    private fun CachedModel.redacted(secret: String): CachedModel = copy(
        id = redactSecret(id, secret),
        displayName = redactSecret(displayName, secret),
        reasoningEfforts = reasoningEfforts?.map { redactSecret(it, secret) },
        thinkingTypes = thinkingTypes?.map { redactSecret(it, secret) },
        capabilities = capabilities.map { redactSecret(it, secret) },
    )

    /**
     * One Gemini list entry: `name`, `displayName`, `inputTokenLimit`, `supportedGenerationMethods`, and the
     * thinking flag Gemini reports per model.
     *
     * A model that cannot `generateContent` is not offered at all: the comma is the filter, not an optimisation.
     */
    private fun geminiModel(item: JSONObject): CachedModel? {
        // A list entry is remote data; a name that would change the path must never reach the picker or a request.
        val name = validGeminiModelId(item.optString("name")) ?: return null
        val methods = item.optJSONArray("supportedGenerationMethods")
        val canGenerate = methods == null || (0 until methods.length()).any { methods.optString(it) == "generateContent" }
        if (!canGenerate) return null
        // Gemini's list has no per-model vision flag; the thinking flag is "thinking" (a boolean).
        val thinking = if (item.has("thinking")) {
            if (item.optBoolean("thinking", false)) listOf("thinking") else emptyList()
        } else {
            null
        }
        return CachedModel(
            id = name,
            displayName = item.optString("displayName"),
            contextWindow = item.optInt("inputTokenLimit", 0).takeIf { it > 0 },
            toolCalls = null,
            thinkingTypes = thinking,
            capabilities = buildList {
                if (item.optBoolean("thinking", false)) add("thinking")
                if (item.has("outputTokenLimit")) add("output_token_limit")
            },
        )
    }

    /**
     * One OpenAI-compatible (or Anthropic) list entry.
     *
     * Which hints exist depends on the vendor, and they are read where they are actually documented rather than
     * guessed: `context_length`/`context_window`/`inputTokenLimit` for the window, `architecture.input_modalities`
     * (OpenRouter) or a `vision` flag for pictures, `supported_parameters` (OpenRouter) or `capabilities` for tools
     * and the reasoning vocabulary.
     */
    private fun openAiModel(item: JSONObject): CachedModel? {
        val id = item.optString("id")
        if (id.isEmpty()) return null
        val architecture = item.optJSONObject("architecture")
        val modalities = architecture?.optJSONArray("input_modalities")
        val vision = when {
            modalities != null -> (0 until modalities.length()).any { modalities.optString(it).equals("image", true) }
            item.has("vision") -> item.optBoolean("vision", false)
            else -> null
        }
        val supported = item.optStringList("supported_parameters")
        val capabilities = item.optStringList("capabilities").orEmpty()
        val tools: Boolean? = when {
            supported != null -> supported.any { it.equals("tools", ignoreCase = true) || it.equals("tool_choice", ignoreCase = true) }
            capabilities.isNotEmpty() ->
                capabilities.any { it.equals("tool_calls", ignoreCase = true) || it.equals("tools", ignoreCase = true) }
            item.has("tool_calls") -> item.optBoolean("tool_calls", false)
            else -> null
        }
        val efforts = item.optStringList("reasoning_efforts")
            ?: supported?.filter { it in REASONING_PARAMETERS }
            ?: item.optJSONObject("thinking")?.optStringList("levels")
        val thinking = item.optStringList("thinking_types")
            ?: item.optJSONObject("thinking")?.optStringList("types")
            ?: supported?.filter { it in THINKING_PARAMETERS }
        return CachedModel(
            id = id,
            displayName = item.optString("displayName").ifEmpty { item.optString("name") },
            contextWindow = (item.optInt("context_length", 0).takeIf { it > 0 }
                ?: item.optInt("context_window", 0).takeIf { it > 0 }
                ?: item.optInt("inputTokenLimit", 0).takeIf { it > 0 }
                ?: architecture?.optInt("context_length", 0)?.takeIf { it > 0 }),
            vision = vision,
            toolCalls = tools,
            reasoningEfforts = efforts,
            thinkingTypes = thinking,
            capabilities = supported ?: capabilities,
        )
    }

    /** The parameter names that mean "this model takes a reasoning level" in an OpenRouter-style `supported_parameters`. */
    private val REASONING_PARAMETERS = setOf("reasoning", "reasoning_effort", "include_reasoning")

    /** The parameter names that mean "this model has an explicit thinking mode". */
    private val THINKING_PARAMETERS = setOf("thinking", "thinking_budget", "reasoning_content")

    private fun nextToken(spec: ProviderSpec, root: JSONObject): String? = when (spec.flavor) {
        ApiFlavor.Gemini -> root.optString("nextPageToken").takeIf { it.isNotEmpty() }
        ApiFlavor.Anthropic -> if (root.optBoolean("has_more", false)) {
            root.optString("last_id").takeIf { it.isNotEmpty() }
        } else {
            null
        }

        ApiFlavor.OpenAi -> null
    }

    /**
     * The 2xx body each flavor must produce for the probe to call the setup working.
     *
     * The probe asks for the shape a plan asks for, so a streaming provider answers with SSE, not
     * with one JSON document. Both are accepted, and both must prove the same thing: a usable
     * envelope and no `error` object (a 200 carrying only keep-alives proves nothing).
     */
    private fun validReply(spec: ProviderSpec, body: String): Boolean {
        val trimmed = body.trimStart()
        // A server that ignores `stream` still answers with the JSON document.
        if (!trimmed.startsWith("{")) return validStreamReply(spec, body)
        val root = try {
            JSONObject(trimmed)
        } catch (e: Exception) {
            return false
        }
        if (root.has("error") && !root.isNull("error")) return false
        return envelope(spec, root)
    }

    /** SSE: every event parses, none is an error object, and one carries the flavor's envelope. */
    private fun validStreamReply(spec: ProviderSpec, body: String): Boolean {
        var sawEnvelope = false
        var sawEvent = false
        for (raw in body.lineSequence()) {
            val line = raw.trim()
            if (!line.startsWith("data:")) continue
            val payload = line.removePrefix("data:").trim()
            if (payload.isEmpty() || payload == "[DONE]") continue
            sawEvent = true
            val root = try {
                JSONObject(payload)
            } catch (e: Exception) {
                return false
            }
            if (root.has("error") && !root.isNull("error")) return false
            if (envelope(spec, root)) sawEnvelope = true
        }
        return sawEvent && sawEnvelope
    }

    /** One chunk: the same envelope, where a stream carries it in `delta` instead of `message`. */
    private fun envelope(spec: ProviderSpec, root: JSONObject): Boolean = when (spec.flavor) {
        ApiFlavor.OpenAi -> {
            // A token-limited reply is fine (content may be ""), but the envelope must be usable.
            val choice = root.optJSONArray("choices")?.optJSONObject(0) ?: return false
            val message = choice.optJSONObject("message") ?: choice.optJSONObject("delta") ?: return false
            message.opt("content") == null || message.opt("content") is String
        }

        ApiFlavor.Anthropic -> {
            val blocks = root.optJSONArray("content") ?: return false
            blocks.length() > 0 && (0 until blocks.length()).all { blocks.optJSONObject(it) != null }
        }

        ApiFlavor.Gemini -> {
            val candidate = root.optJSONArray("candidates")?.optJSONObject(0) ?: return false
            val content = candidate.optJSONObject("content") ?: return false
            content.optJSONArray("parts") != null
        }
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
        /** Anthropic/Gemini page through model lists; this bounds a misbehaving server. */
        const val MAX_PAGES = 10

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
