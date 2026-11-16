package dev.pocketagent.llm.okhttp

import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.PendingTurn
import dev.pocketagent.llm.RetryPolicy
import dev.pocketagent.llm.StopReason
import dev.pocketagent.llm.ToolCall
import dev.pocketagent.llm.ToolSpec
import dev.pocketagent.llm.Turn
import dev.pocketagent.llm.Usage
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.InterruptedIOException
import java.security.GeneralSecurityException
import java.util.Base64
import java.util.TreeMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLException

/**
 * Hand-written OpenAI-compatible Chat Completions client for the M0-D adapter contract.
 *
 * - One blocking worker thread per call, so [PendingTurn.cancel] can race [PendingTurn.await].
 * - OkHttp only; JSON via org.json (provided by the Android framework at runtime, zero APK cost).
 * - Redirects are never followed; the Authorization header only ever goes to the configured URL.
 * - Retry policy is exactly [RetryPolicy]: 429/500/502/503/504, max 3 attempts, Retry-After capped
 *   at 2 s, else 200 ms then 400 ms backoff. Nothing is retried after a success or a parse failure.
 * - [ChatRequest.timeoutMs] is a whole-call deadline across ALL attempts and back-offs: each
 *   attempt's OkHttp call timeout is the remaining budget, and a back-off that cannot fit in the
 *   remaining budget fails with [LlmError.Timeout] instead of sleeping. Connect/read/write timeouts
 *   of the default client are disabled so this deadline governs.
 * - TLS handshake / certificate failures map to [LlmError.Tls] and are never retried.
 */
class OkHttpChatClient(
    baseUrl: String,
    private val apiKey: String,
    private val http: OkHttpClient = DEFAULT_HTTP_CLIENT,
) : ChatClient {

    private val endpoint: HttpUrl = run {
        val base = if (baseUrl.endsWith('/')) baseUrl else "$baseUrl/"
        base.toHttpUrl().resolve("chat/completions")
            ?: throw IllegalArgumentException("cannot resolve chat/completions against '$baseUrl'")
    }

    override fun start(request: ChatRequest): PendingTurn = PendingCall(request).start()

    private inner class PendingCall(private val request: ChatRequest) : PendingTurn {

        private val cancelled = AtomicBoolean(false)

        @Volatile
        private var activeCall: Call? = null

        @Volatile
        private var turn: Turn? = null

        @Volatile
        private var failure: LlmError? = null

        private val worker = Thread({ executeSafely() }, "pocket-agent-llm-call").apply { isDaemon = true }

        fun start(): PendingTurn {
            worker.start()
            return this
        }

        override fun await(): Turn {
            try {
                worker.join()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw LlmError.Cancelled()
            }
            if (cancelled.get()) throw LlmError.Cancelled()
            failure?.let { throw it }
            return turn ?: throw LlmError.Malformed("internal error: the call finished without a result")
        }

        override fun cancel() {
            if (!cancelled.compareAndSet(false, true)) return
            activeCall?.cancel()
            worker.interrupt()
        }

        private fun executeSafely() {
            try {
                turn = execute()
            } catch (e: LlmError) {
                failure = e
            } catch (e: InterruptedException) {
                failure = LlmError.Cancelled()
            } catch (e: Exception) {
                // await() must only ever throw LlmError; surface internal bugs as Malformed.
                failure = LlmError.Malformed("internal ${e.javaClass.simpleName}: ${e.message}")
            }
        }

        private fun execute(): Turn {
            val payload = RequestJson.encode(request)
            val deadlineAt = deadlineNanos(request.timeoutMs)
            val client = http.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                // Each attempt is bounded by the remaining whole-call budget (Call.timeout below).
                .callTimeout(0, TimeUnit.MILLISECONDS)
                .build()

            var attempt = 0
            while (true) {
                attempt++
                if (cancelled.get()) throw LlmError.Cancelled()
                val remainingMs = remainingMillis(deadlineAt)
                if (remainingMs <= 0L) throw LlmError.Timeout()
                val outgoing = Request.Builder()
                    .url(endpoint)
                    .header("Authorization", "Bearer $apiKey")
                    .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                    .build()
                val call = client.newCall(outgoing)
                activeCall = call
                if (remainingMs != NO_DEADLINE) {
                    call.timeout().timeout(remainingMs, TimeUnit.MILLISECONDS)
                }
                if (cancelled.get()) {
                    call.cancel()
                    throw LlmError.Cancelled()
                }
                val response = try {
                    call.execute()
                } catch (e: IOException) {
                    throw asLlmError(e, duringBody = false)
                }
                response.use { received ->
                    val code = received.code
                    if (isRetryable(code) && attempt < RetryPolicy.MAX_ATTEMPTS) {
                        received.body?.close()
                        val delayMs = retryDelayMillis(received, attempt)
                        if (cancelled.get()) throw LlmError.Cancelled()
                        val remainingBeforeSleep = remainingMillis(deadlineAt)
                        // Contract: the deadline spans the back-off; never sleep past it.
                        if (remainingBeforeSleep <= 0L || remainingBeforeSleep < delayMs) {
                            throw LlmError.Timeout()
                        }
                        try {
                            Thread.sleep(delayMs)
                        } catch (e: InterruptedException) {
                            throw LlmError.Cancelled()
                        }
                        return@use
                    }
                    if (code !in 200..299) {
                        val body = try {
                            received.body?.string().orEmpty()
                        } catch (e: IOException) {
                            throw asLlmError(e, duringBody = true)
                        }
                        throw LlmError.Http(code, body, attempt)
                    }
                    return if (request.stream) parseStream(received, attempt)
                    else parseNonStream(received, attempt)
                }
            }
        }

        /** [System.nanoTime] value of the whole-call deadline, or [NO_DEADLINE] when disabled. */
        private fun deadlineNanos(timeoutMs: Long): Long {
            if (timeoutMs <= 0L) return NO_DEADLINE
            val millis = timeoutMs.coerceAtMost(NO_DEADLINE / 1_000_000L)
            return System.nanoTime() + millis * 1_000_000L
        }

        private fun remainingMillis(deadlineAt: Long): Long =
            if (deadlineAt == NO_DEADLINE) NO_DEADLINE
            else (deadlineAt - System.nanoTime()) / 1_000_000L

        private fun asLlmError(e: IOException, duringBody: Boolean): LlmError = when {
            cancelled.get() -> LlmError.Cancelled()
            e is InterruptedIOException -> LlmError.Timeout()
            isTlsFailure(e) -> LlmError.Tls(tlsDetail(e))
            else -> LlmError.Truncated(
                "${if (duringBody) "response body" else "request"} I/O failed: " +
                    (e.message ?: e.javaClass.simpleName),
            )
        }

        /** A handshake/certificate failure anywhere in the cause chain (OkHttp may wrap JSSE errors). */
        private fun isTlsFailure(error: Throwable): Boolean {
            var cause: Throwable? = error
            var depth = 0
            while (cause != null && depth++ < 8) {
                if (cause is SSLException || cause is GeneralSecurityException) return true
                cause = cause.cause
            }
            return false
        }

        private fun tlsDetail(error: Throwable): String {
            val parts = ArrayList<String>(3)
            var cause: Throwable? = error
            var depth = 0
            while (cause != null && depth++ < 4) {
                parts.add("${cause.javaClass.simpleName}: ${cause.message}")
                cause = cause.cause
            }
            return parts.joinToString(" <- ")
        }

        private fun isRetryable(code: Int): Boolean =
            code == 429 || code == 500 || code == 502 || code == 503 || code == 504

        private fun retryDelayMillis(response: Response, attempt: Int): Long {
            val retryAfterSeconds = response.header("Retry-After")?.trim()?.toLongOrNull()
            if (retryAfterSeconds != null && retryAfterSeconds >= 0) {
                val cappedSeconds = retryAfterSeconds.coerceAtMost(RetryPolicy.RETRY_AFTER_CAP_MS / 1000)
                return cappedSeconds * 1000
            }
            return 200L shl (attempt - 1)
        }

        private fun parseStream(response: Response, attempt: Int): Turn {
            val body = response.body ?: throw LlmError.Empty()
            val reader = BufferedReader(InputStreamReader(body.byteStream(), Charsets.UTF_8))

            val text = StringBuilder()
            var textSeen = false
            val reasoning = StringBuilder()
            var reasoningSeen = false
            var finishReason: String? = null
            var choiceSeen = false
            var usage: Usage? = null
            val toolCalls = TreeMap<Int, ToolCallAccumulator>()
            val pendingData = ArrayList<String>(1)

            while (true) {
                val line = try {
                    reader.readLine()
                } catch (e: IOException) {
                    throw asLlmError(e, duringBody = true)
                }
                if (line == null) break
                if (line.isEmpty()) {
                    if (pendingData.isEmpty()) continue
                    val payload = pendingData.joinToString("\n")
                    pendingData.clear()
                    if (payload == "[DONE]") break
                    val chunk = try {
                        JSONObject(payload)
                    } catch (e: JSONException) {
                        throw LlmError.Malformed("SSE data is not a JSON object: ${abbreviate(payload)}")
                    }
                    val choices = chunk.optJSONArray("choices")
                    if (choices != null) {
                        for (index in 0 until choices.length()) {
                            val choice = choices.optJSONObject(index) ?: continue
                            choiceSeen = true
                            if (choice.optInt("index", 0) != 0) continue
                            val delta = choice.optJSONObject("delta")
                            if (delta != null) {
                                if (delta.has("content") && !delta.isNull("content")) {
                                    val piece = delta.optString("content", "")
                                    if (piece.isNotEmpty()) {
                                        text.append(piece)
                                        textSeen = true
                                    }
                                }
                                val reasoningPiece = stringOrNull(delta, "reasoning")
                                    ?: stringOrNull(delta, "reasoning_content")
                                if (!reasoningPiece.isNullOrEmpty()) {
                                    reasoning.append(reasoningPiece)
                                    reasoningSeen = true
                                }
                                delta.optJSONArray("tool_calls")?.let { fragments ->
                                    for (fragmentIndex in 0 until fragments.length()) {
                                        val fragment = fragments.optJSONObject(fragmentIndex) ?: continue
                                        val toolIndex = if (fragment.has("index")) {
                                            fragment.optInt("index", fragmentIndex)
                                        } else {
                                            fragmentIndex
                                        }
                                        val accumulator = toolCalls.getOrPut(toolIndex) {
                                            ToolCallAccumulator(toolIndex)
                                        }
                                        stringOrNull(fragment, "id")?.let { accumulator.id = it }
                                        fragment.optJSONObject("function")?.let { function ->
                                            stringOrNull(function, "name")?.let { accumulator.name = it }
                                            stringOrNull(function, "arguments")?.let { accumulator.arguments.append(it) }
                                        }
                                    }
                                }
                            }
                            stringOrNull(choice, "finish_reason")?.let {
                                if (it.isNotEmpty()) finishReason = it
                            }
                        }
                    }
                    chunk.optJSONObject("usage")?.let { usage = decodeUsage(it) }
                } else if (line.startsWith(":")) {
                    continue // SSE comment / keep-alive.
                } else if (line.startsWith("data:")) {
                    var value = line.substring(5)
                    if (value.startsWith(" ")) value = value.substring(1)
                    pendingData.add(value)
                }
                // event:/id:/retry: fields carry nothing we need and are ignored.
            }

            if (finishReason != null) {
                val calls = finalizeToolCalls(toolCalls)
                val finalText = if (textSeen) text.toString() else null
                val finalReasoning = if (reasoningSeen) reasoning.toString() else null
                if (finalText == null && finalReasoning == null && calls.isEmpty()) throw LlmError.Empty()
                return Turn(
                    text = finalText,
                    reasoning = finalReasoning,
                    toolCalls = calls,
                    stop = stopReason(finishReason),
                    usage = usage,
                    attempts = attempt,
                )
            }
            if (cancelled.get()) throw LlmError.Cancelled()
            if (!choiceSeen) throw LlmError.Empty()
            throw LlmError.Truncated("stream ended before any finish_reason")
        }

        private fun parseNonStream(response: Response, attempt: Int): Turn {
            val payload = try {
                response.body?.string().orEmpty()
            } catch (e: IOException) {
                throw asLlmError(e, duringBody = true)
            }
            val root = try {
                JSONObject(payload)
            } catch (e: JSONException) {
                throw LlmError.Malformed("response body is not a JSON object: ${abbreviate(payload)}")
            }
            val choices = root.optJSONArray("choices")
            if (choices == null || choices.length() == 0) throw LlmError.Empty()
            val choice = choices.optJSONObject(0) ?: throw LlmError.Empty()
            val message = choice.optJSONObject("message")

            val text = message?.let { stringOrNull(it, "content") }
            val reasoning = message?.let { decodeReasoning(it) }
            val toolCalls = message?.let { decodeNonStreamToolCalls(it) } ?: emptyList()
            val finishReason = stringOrNull(choice, "finish_reason")
            val usage = root.optJSONObject("usage")?.let { decodeUsage(it) }

            if (text == null && reasoning == null && toolCalls.isEmpty()) throw LlmError.Empty()
            // Contract: a missing/null finish_reason in a non-stream response is Unknown("") - the
            // payload is still usable, but callers must not treat it as success.
            val stop = if (finishReason.isNullOrEmpty()) StopReason.Unknown("") else stopReason(finishReason)
            return Turn(
                text = text,
                reasoning = reasoning,
                toolCalls = toolCalls,
                stop = stop,
                usage = usage,
                attempts = attempt,
            )
        }

        private fun decodeReasoning(message: JSONObject): String? {
            stringOrNull(message, "reasoning")?.takeIf { it.isNotEmpty() }?.let { return it }
            stringOrNull(message, "reasoning_content")?.takeIf { it.isNotEmpty() }?.let { return it }
            val details = message.optJSONArray("reasoning_details") ?: return null
            val summaries = (0 until details.length()).mapNotNull { index ->
                details.optJSONObject(index)?.let { detail -> stringOrNull(detail, "summary") }
                    ?.takeIf { it.isNotEmpty() }
            }
            return summaries.takeIf { it.isNotEmpty() }?.joinToString("\n")
        }

        private fun decodeNonStreamToolCalls(message: JSONObject): List<ToolCall> {
            val calls = message.optJSONArray("tool_calls") ?: return emptyList()
            return (0 until calls.length()).map { index ->
                val call = calls.optJSONObject(index)
                    ?: throw LlmError.Malformed("tool_calls[$index] is not an object")
                val id = stringOrNull(call, "id")?.takeIf { it.isNotEmpty() }
                    ?: throw LlmError.Malformed("tool_calls[$index] has no id")
                val function = call.optJSONObject("function")
                    ?: throw LlmError.Malformed("tool call $id has no function object")
                val name = stringOrNull(function, "name")?.takeIf { it.isNotEmpty() }
                    ?: throw LlmError.Malformed("tool call $id has no function name")
                val arguments = stringOrNull(function, "arguments")
                    ?: throw LlmError.Malformed("tool call $id has no arguments")
                validateArguments(id, arguments)
                ToolCall(id, name, arguments)
            }
        }

        private fun finalizeToolCalls(accumulators: TreeMap<Int, ToolCallAccumulator>): List<ToolCall> =
            accumulators.values.map { accumulator ->
                val id = accumulator.id?.takeIf { it.isNotEmpty() }
                    ?: throw LlmError.Malformed("tool call at index ${accumulator.index} has no id")
                val name = accumulator.name?.takeIf { it.isNotEmpty() }
                    ?: throw LlmError.Malformed("tool call $id has no function name")
                val arguments = accumulator.arguments.toString()
                validateArguments(id, arguments)
                ToolCall(id, name, arguments)
            }

        private fun validateArguments(toolCallId: String, arguments: String) {
            try {
                JSONObject(arguments)
            } catch (e: JSONException) {
                throw LlmError.Malformed(
                    "tool call $toolCallId arguments are not a JSON object: ${abbreviate(arguments)}",
                )
            }
        }

        private fun decodeUsage(usage: JSONObject): Usage {
            val cachedInputTokens = usage.optJSONObject("prompt_tokens_details")?.let { details ->
                if (details.has("cached_tokens")) details.optInt("cached_tokens", 0)
                else details.optInt("cached_read_tokens", 0)
            } ?: 0
            val reasoningTokens = usage.optJSONObject("completion_tokens_details")
                ?.optInt("reasoning_tokens", 0) ?: 0
            return Usage(
                inputTokens = usage.optInt("prompt_tokens", 0),
                outputTokens = usage.optInt("completion_tokens", 0),
                cachedInputTokens = cachedInputTokens,
                reasoningTokens = reasoningTokens,
            )
        }
    }
}

private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

/** Sentinel for "no whole-call deadline" (`ChatRequest.timeoutMs <= 0`). */
private const val NO_DEADLINE = Long.MAX_VALUE

/**
 * Shared default. Socket-level timeouts are disabled because the contract's deadline is the whole
 * call across attempts (`ChatRequest.timeoutMs`, applied as the remaining budget on each attempt's
 * Call timeout); per-call clients are derived with `newBuilder()`, which keeps this client's
 * connection pool and dispatcher.
 */
private val DEFAULT_HTTP_CLIENT: OkHttpClient = OkHttpClient.Builder()
    .followRedirects(false)
    .followSslRedirects(false)
    .connectTimeout(0, TimeUnit.MILLISECONDS)
    .readTimeout(0, TimeUnit.MILLISECONDS)
    .writeTimeout(0, TimeUnit.MILLISECONDS)
    .build()

private class ToolCallAccumulator(val index: Int) {
    var id: String? = null
    var name: String? = null
    val arguments = StringBuilder()
}

private fun stringOrNull(source: JSONObject, key: String): String? =
    if (source.has(key) && !source.isNull(key)) source.optString(key, null) else null

private fun stopReason(raw: String): StopReason = when (raw) {
    "tool_calls", "function_call" -> StopReason.ToolUse
    "stop" -> StopReason.EndTurn
    "length" -> StopReason.MaxTokens
    "content_filter" -> StopReason.ContentFilter
    else -> StopReason.Unknown(raw)
}

private fun abbreviate(text: String, max: Int = 200): String =
    if (text.length <= max) text else text.take(max) + "\u2026"

/** Serializes [ChatRequest] into the OpenAI Chat Completions request body. */
internal object RequestJson {

    fun encode(request: ChatRequest): String {
        val body = JSONObject()
        body.put("model", request.model)
        body.put("messages", JSONArray().apply {
            request.messages.forEach { message -> put(encodeMessage(message)) }
        })
        if (request.tools.isNotEmpty()) {
            body.put("tools", JSONArray().apply {
                request.tools.forEach { tool -> put(encodeTool(tool)) }
            })
            body.put("tool_choice", "auto")
        }
        body.put("stream", request.stream)
        if (request.stream) {
            body.put("stream_options", JSONObject().put("include_usage", true))
        }
        return body.toString()
    }

    private fun encodeTool(tool: ToolSpec): JSONObject = JSONObject().apply {
        put("type", "function")
        put("function", JSONObject().apply {
            put("name", tool.name)
            put("description", tool.description)
            put("parameters", encodeParameters(tool))
        })
    }

    private fun encodeParameters(tool: ToolSpec): JSONObject = try {
        JSONObject(tool.parametersJsonSchema)
    } catch (e: JSONException) {
        throw LlmError.Malformed(
            "tool '${tool.name}' parametersJsonSchema is not a JSON object: " +
                abbreviate(tool.parametersJsonSchema),
        )
    }

    private fun encodeMessage(message: Message): JSONObject = when (message) {
        is Message.System -> JSONObject().apply {
            put("role", "system")
            put("content", message.text)
        }

        is Message.User -> JSONObject().apply {
            put("role", "user")
            put("content", encodeUserContent(message.parts))
        }

        is Message.Assistant -> JSONObject().apply {
            put("role", "assistant")
            put("content", message.text ?: JSONObject.NULL)
            if (message.toolCalls.isNotEmpty()) {
                put("tool_calls", JSONArray().apply {
                    message.toolCalls.forEach { call ->
                        put(JSONObject().apply {
                            put("id", call.id)
                            put("type", "function")
                            put("function", JSONObject().apply {
                                put("name", call.name)
                                // Tool arguments stay raw JSON text; no re-encoding.
                                put("arguments", call.argumentsJson)
                            })
                        })
                    }
                })
            }
        }

        is Message.ToolResult -> JSONObject().apply {
            put("role", "tool")
            put("tool_call_id", message.toolCallId)
            put("content", message.content)
        }
    }

    private fun encodeUserContent(parts: List<Part>): Any {
        if (parts.size == 1 && parts[0] is Part.Text) {
            return (parts[0] as Part.Text).text
        }
        return JSONArray().apply {
            parts.forEach { part ->
                put(when (part) {
                    is Part.Text -> JSONObject().apply {
                        put("type", "text")
                        put("text", part.text)
                    }

                    is Part.Image -> JSONObject().apply {
                        put("type", "image_url")
                        put("image_url", JSONObject().put(
                            "url",
                            "data:${part.mime};base64," + Base64.getEncoder().encodeToString(part.bytes),
                        ))
                    }
                })
            }
        }
    }
}
