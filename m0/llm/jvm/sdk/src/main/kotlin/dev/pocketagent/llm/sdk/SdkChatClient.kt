package dev.pocketagent.llm.sdk

import com.fasterxml.jackson.databind.json.JsonMapper
import com.openai.client.OpenAIClient
import com.openai.client.okhttp.OpenAIOkHttpClient
import com.openai.core.JsonValue
import com.openai.core.LogLevel
import com.openai.core.RequestOptions
import com.openai.core.http.Headers
import com.openai.core.http.StreamResponse
import com.openai.errors.OpenAIInvalidDataException
import com.openai.errors.OpenAIIoException
import com.openai.errors.OpenAIServiceException
import com.openai.errors.SseException
import com.openai.models.FunctionDefinition
import com.openai.models.FunctionParameters
import com.openai.models.chat.completions.ChatCompletion
import com.openai.models.chat.completions.ChatCompletionAssistantMessageParam
import com.openai.models.chat.completions.ChatCompletionChunk
import com.openai.models.chat.completions.ChatCompletionContentPart
import com.openai.models.chat.completions.ChatCompletionContentPartImage
import com.openai.models.chat.completions.ChatCompletionContentPartText
import com.openai.models.chat.completions.ChatCompletionCreateParams
import com.openai.models.chat.completions.ChatCompletionFunctionTool
import com.openai.models.chat.completions.ChatCompletionMessageFunctionToolCall
import com.openai.models.chat.completions.ChatCompletionMessageParam
import com.openai.models.chat.completions.ChatCompletionMessageToolCall
import com.openai.models.chat.completions.ChatCompletionStreamOptions
import com.openai.models.chat.completions.ChatCompletionSystemMessageParam
import com.openai.models.chat.completions.ChatCompletionTool
import com.openai.models.chat.completions.ChatCompletionToolChoiceOption
import com.openai.models.chat.completions.ChatCompletionToolMessageParam
import com.openai.models.chat.completions.ChatCompletionUserMessageParam
import com.openai.models.completions.CompletionUsage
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
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.time.Duration
import java.util.Base64
import java.util.TreeMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.Response

/**
 * M0-D spike: the same ChatClient contract implemented on top of the official
 * com.openai:openai-java SDK (4.105.0), blocking API.
 *
 * The SDK owns protocol/serialization/SSE; this class owns the contract's
 * stricter retry policy, whole-call deadline, cancellation and the mapping of
 * SDK models/errors onto the contract types.
 */
class SdkChatClient(
    baseUrl: String,
    apiKey: String,
) : ChatClient {

    private val capture = ThreadLocal<AtomicReference<Call?>?>()

    private val client: OpenAIClient = OpenAIOkHttpClient.builder()
        .apiKey(apiKey)
        .baseUrl(baseUrl)
        .maxRetries(0)                 // RetryPolicy is implemented here, not by the SDK.
        .followRedirects(false)        // Contract: 3xx is an error, never followed.
        .logLevel(LogLevel.OFF)       // Never log bodies/headers.
        .addInterceptor(CallCaptureInterceptor())
        .build()

    override fun start(request: ChatRequest): PendingTurn = SdkPendingTurn(request)

    private inner class CallCaptureInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            // The blocking SDK calls OkHttp from the thread executing await(), so a
            // thread-local binds the in-flight OkHttp Call to its PendingTurn. This is
            // the only way to cancel before the SDK has handed back a StreamResponse.
            capture.get()?.set(chain.call())
            return chain.proceed(chain.request())
        }
    }

    private fun buildParams(request: ChatRequest): ChatCompletionCreateParams {
        val builder = ChatCompletionCreateParams.builder()
            .model(request.model)
            .messages(request.messages.map(::toParam))
            .toolChoice(ChatCompletionToolChoiceOption.Auto.AUTO)
        if (request.tools.isNotEmpty()) {
            builder.tools(request.tools.map(::toTool))
        }
        if (request.stream) {
            // createStreaming() injects "stream": true itself (verified against 4.105.0).
            builder.streamOptions(
                ChatCompletionStreamOptions.builder().includeUsage(true).build()
            )
        }
        return builder.build()
    }

    private fun toParam(message: Message): ChatCompletionMessageParam = when (message) {
        is Message.System -> ChatCompletionMessageParam.ofSystem(
            ChatCompletionSystemMessageParam.builder().content(message.text).build()
        )

        is Message.User -> {
            val parts = message.parts
            val onlyText = parts.singleOrNull() as? Part.Text
            val user = ChatCompletionUserMessageParam.builder()
            if (onlyText != null) {
                // Recorded shape: a single text part is a plain string, not an array.
                user.content(onlyText.text)
            } else {
                user.contentOfArrayOfContentParts(parts.map(::toContentPart))
            }
            ChatCompletionMessageParam.ofUser(user.build())
        }

        is Message.Assistant -> {
            val assistant = ChatCompletionAssistantMessageParam.builder()
            message.text?.let(assistant::content)
            if (message.toolCalls.isNotEmpty()) {
                assistant.toolCalls(message.toolCalls.map { call ->
                    ChatCompletionMessageToolCall.ofFunction(
                        ChatCompletionMessageFunctionToolCall.builder()
                            .id(call.id)
                            .function(
                                ChatCompletionMessageFunctionToolCall.Function.builder()
                                    .name(call.name)
                                    .arguments(call.argumentsJson)
                                    .build()
                            )
                            .build()
                    )
                })
            }
            ChatCompletionMessageParam.ofAssistant(assistant.build())
        }

        is Message.ToolResult -> ChatCompletionMessageParam.ofTool(
            ChatCompletionToolMessageParam.builder()
                .toolCallId(message.toolCallId)
                .content(message.content)
                .build()
        )
    }

    private fun toContentPart(part: Part): ChatCompletionContentPart = when (part) {
        is Part.Text -> ChatCompletionContentPart.ofText(
            ChatCompletionContentPartText.builder().text(part.text).build()
        )

        is Part.Image -> {
            val base64 = Base64.getEncoder().encodeToString(part.bytes)
            ChatCompletionContentPart.ofImageUrl(
                ChatCompletionContentPartImage.builder()
                    .imageUrl(
                        ChatCompletionContentPartImage.ImageUrl.builder()
                            .url("data:${part.mime};base64,$base64")
                            .build()
                    )
                    .build()
            )
        }
    }

    private fun toTool(spec: ToolSpec): ChatCompletionTool {
        val schema = JSON.readTree(spec.parametersJsonSchema)
        require(schema.isObject) { "tool ${spec.name} parameters must be a JSON object" }
        val parameters = FunctionParameters.builder()
        schema.fields().forEach { (key, value) ->
            parameters.putAdditionalProperty(key, JsonValue.fromJsonNode(value))
        }
        return ChatCompletionTool.ofFunction(
            ChatCompletionFunctionTool.builder()
                .function(
                    FunctionDefinition.builder()
                        .name(spec.name)
                        .description(spec.description)
                        .parameters(parameters.build())
                        .build()
                )
                .build()
        )
    }

    private inner class SdkPendingTurn(private val request: ChatRequest) : PendingTurn {
        private val cancelled = AtomicBoolean(false)
        private val finished = CountDownLatch(1)
        private val call = AtomicReference<Call?>()
        private val stream = AtomicReference<StreamResponse<ChatCompletionChunk>?>()
        private var thread: Thread? = null

        @Volatile
        private var outcome: Result<Turn>? = null

        init {
            val t = Thread({
                capture.set(call)
                val result = runCatching { runCall() }
                outcome = result
                // A cancelled turn's result is discarded.
                if (!cancelled.get()) finished.countDown()
                capture.remove()
            }, "sdk-chat-call")
            t.isDaemon = true
            thread = t
            t.start()
        }

        override fun await(): Turn {
            finished.await()
            if (cancelled.get()) throw LlmError.Cancelled()
            val result = outcome ?: throw LlmError.Cancelled()
            return result.getOrThrow()
        }

        override fun cancel() {
            if (!cancelled.compareAndSet(false, true)) return
            try {
                stream.get()?.close()
            } catch (_: Throwable) {
            }
            try {
                call.get()?.cancel()
            } catch (_: Throwable) {
            }
            thread?.interrupt()
            finished.countDown()
        }

        private fun throwIfCancelled() {
            if (cancelled.get()) throw LlmError.Cancelled()
        }

        private fun runCall(): Turn {
            val deadlineNanos = System.nanoTime() + request.timeoutMs * 1_000_000L
            var attempts = 0
            while (true) {
                throwIfCancelled()
                attempts++
                val remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L
                if (remainingMs <= 0) throw LlmError.Timeout()
                try {
                    return if (request.stream) {
                        runStreaming(attempts, remainingMs)
                    } else {
                        runNonStreaming(attempts, remainingMs)
                    }
                } catch (e: OpenAIServiceException) {
                    val code = e.statusCode()
                    if (code in RETRYABLE && attempts < RetryPolicy.MAX_ATTEMPTS) {
                        throwIfCancelled()
                        val waitMs = retryAfterMs(e.headers()) ?: (200L shl (attempts - 1))
                        sleepInterruptibly(waitMs, deadlineNanos)
                        continue
                    }
                    throw LlmError.Http(code, errorBodyText(e), attempts)
                } catch (e: LlmError) {
                    throw e
                } catch (e: Throwable) {
                    if (cancelled.get()) throw LlmError.Cancelled()
                    throw mapThrowable(e, attempts)
                }
            }
        }

        private fun runNonStreaming(attempts: Int, remainingMs: Long): Turn {
            val params = buildParams(request)
            val options = requestOptions(remainingMs)
            val completion: ChatCompletion = client.chat().completions().create(params, options)
            throwIfCancelled()

            val choices = completion.choices()
            if (choices.isEmpty()) throw LlmError.Empty()
            val choice = choices.first()
            val message = choice.message()
            val text = message.content().orElse(null)
            val reasoning = reasoningFromMessage(message)
            val calls = toolCallsFromMessage(message)
            val finishField = choice._finishReason()
            val rawFinish = if (finishField.isMissing() || finishField.isNull()) "" else choice.finishReason().asString()
            val stop = mapStop(rawFinish)

            if (text.isNullOrEmpty() && reasoning.isNullOrEmpty() && calls.isEmpty()) {
                throw LlmError.Empty()
            }
            return Turn(
                text = text,
                reasoning = reasoning,
                toolCalls = calls,
                stop = stop,
                usage = completion.usage().map(::toUsage).orElse(null),
                attempts = attempts,
            )
        }

        private fun runStreaming(attempts: Int, remainingMs: Long): Turn {
            val params = buildParams(request)
            val response = client.chat().completions()
                .createStreaming(params, requestOptions(remainingMs))
            stream.set(response)
            val acc = StreamAccumulator()
            try {
                throwIfCancelled()
                val iterator = response.stream().iterator()
                while (iterator.hasNext()) {
                    throwIfCancelled()
                    acc.accept(iterator.next())
                }
            } catch (e: Throwable) {
                if (cancelled.get()) throw LlmError.Cancelled()
                if (e is OpenAIServiceException) throw e
                if (e is SseException || e is OpenAIInvalidDataException) {
                    throw LlmError.Malformed(detail(e))
                }
                if (hasCause<com.fasterxml.jackson.core.JsonProcessingException>(e)) {
                    throw LlmError.Malformed(detail(e))
                }
                if (isTimeout(e)) throw LlmError.Timeout()
                if (isIoFailure(e)) {
                    // A clean [DONE] is optional; a finish_reason already received is
                    // enough to accept a stream that drops afterwards.
                    return acc.finish(attempts)
                }
                throw LlmError.Malformed(detail(e))
            } finally {
                try {
                    response.close()
                } catch (_: Throwable) {
                }
                stream.set(null)
            }
            return acc.finish(attempts)
        }
    }

    private fun requestOptions(remainingMs: Long): RequestOptions =
        RequestOptions.builder()
            .timeout(Duration.ofMillis(remainingMs.coerceAtLeast(1)))
            .build()

    private fun reasoningFromMessage(message: com.openai.models.chat.completions.ChatCompletionMessage): String? {
        val extra = message._additionalProperties()
        // DeepSeek proxy sends reasoning_content (plain) or reasoning_details (OpenAI style).
        (extra["reasoning_content"] ?: extra["reasoning"])?.asString()?.orElse(null)?.let { return it }
        val details = extra["reasoning_details"]?.asArray()?.orElse(null) ?: return null
        val summaries = details.mapNotNull { node ->
            node.asObject().orElse(null)
                ?.takeIf { it["type"]?.asString()?.orElse(null) == "reasoning.summary" }
                ?.get("summary")?.asString()?.orElse(null)
        }.filter { it.isNotEmpty() }
        return if (summaries.isEmpty()) null else summaries.joinToString("\n")
    }

    private fun toolCallsFromMessage(
        message: com.openai.models.chat.completions.ChatCompletionMessage,
    ): List<ToolCall> {
        val raw = message.toolCalls().orElse(null) ?: return emptyList()
        return raw.mapIndexed { i, call ->
            if (!call.isFunction()) throw LlmError.Malformed("tool call $i is not a function call")
            val fn = call.asFunction()
            val id = fn.id()
            if (id.isEmpty()) throw LlmError.Malformed("tool call $i has no id")
            val name = fn.function().name()
            if (name.isEmpty()) throw LlmError.Malformed("tool call $i has no name")
            val args = fn.function().arguments()
            validateArguments(args)
            ToolCall(id = id, name = name, argumentsJson = args)
        }
    }

    private inner class StreamAccumulator {
        private val text = StringBuilder()
        private val reasoning = StringBuilder()
        private val calls = TreeMap<Long, MutableCall>()
        private var finish: String? = null
        private var usage: Usage? = null
        private var sawChoice = false

        fun accept(chunk: ChatCompletionChunk) {
            chunk.usage().ifPresent { usage = toUsage(it) }
            for (choice in chunk.choices()) {
                sawChoice = true
                if (choice.index() != 0L) continue
                choice.finishReason().ifPresent { finish = it.asString() }
                val delta = choice.delta()
                delta.content().ifPresent { text.append(it) }
                val extra = delta._additionalProperties()
                (extra["reasoning"] ?: extra["reasoning_content"])
                    ?.asString()?.ifPresent { reasoning.append(it) }
                delta.toolCalls().ifPresent { list ->
                    for (tc in list) {
                        val slot = calls.getOrPut(tc.index()) { MutableCall() }
                        tc.id().ifPresent { if (it.isNotEmpty()) slot.id = it }
                        tc.function().ifPresent { fn ->
                            fn.name().ifPresent { if (it.isNotEmpty()) slot.name = it }
                            fn.arguments().ifPresent { slot.arguments.append(it) }
                        }
                    }
                }
            }
        }

        fun finish(attempts: Int): Turn {
            val rawFinish = finish
            if (rawFinish == null) {
                if (!sawChoice) throw LlmError.Empty()
                throw LlmError.Truncated("stream ended before finish_reason")
            }
            val toolCalls = calls.values.mapIndexed { i, slot ->
                val id = slot.id ?: throw LlmError.Malformed("tool call $i has no id")
                val name = slot.name ?: throw LlmError.Malformed("tool call $i has no name")
                val args = slot.arguments.toString()
                validateArguments(args)
                ToolCall(id = id, name = name, argumentsJson = args)
            }
            val textOut = text.toString().ifEmpty { null }
            val reasoningOut = reasoning.toString().ifEmpty { null }
            if (textOut == null && reasoningOut == null && toolCalls.isEmpty()) {
                throw LlmError.Empty()
            }
            return Turn(
                text = textOut,
                reasoning = reasoningOut,
                toolCalls = toolCalls,
                stop = mapStop(rawFinish),
                usage = usage,
                attempts = attempts,
            )
        }
    }

    private class MutableCall {
        var id: String? = null
        var name: String? = null
        val arguments = StringBuilder()
    }

    private fun mapStop(raw: String): StopReason = when (raw) {
        "tool_calls", "function_call" -> StopReason.ToolUse
        "stop" -> StopReason.EndTurn
        "length" -> StopReason.MaxTokens
        "content_filter" -> StopReason.ContentFilter
        else -> StopReason.Unknown(raw)
    }

    private fun toUsage(usage: CompletionUsage): Usage {
        val prompt = usage.promptTokens().toInt()
        val completion = usage.completionTokens().toInt()

        // prompt_tokens_details.cached_tokens is a first-class SDK field now; the
        // proxy also sends cached_read_tokens, which only exists in additional
        // properties. Prefer the additional-property spelling the server used.
        val promptDetails = usage.promptTokensDetails().orElse(null)
        val cached = promptDetails?.let { details ->
            details._additionalProperties()["cached_tokens"]?.asNumber()?.orElse(null)?.toInt()
                ?: details._additionalProperties()["cached_read_tokens"]?.asNumber()?.orElse(null)?.toInt()
                ?: details.cachedTokens().orElse(null)?.toInt()
        } ?: 0

        val completionDetails = usage.completionTokensDetails().orElse(null)
        val reasoning = completionDetails?.let { details ->
            details._additionalProperties()["reasoning_tokens"]?.asNumber()?.orElse(null)?.toInt()
                ?: details.reasoningTokens().orElse(null)?.toInt()
        } ?: 0

        return Usage(
            inputTokens = prompt,
            outputTokens = completion,
            cachedInputTokens = cached,
            reasoningTokens = reasoning,
        )
    }

    private fun validateArguments(args: String) {
        if (args.isBlank()) throw LlmError.Malformed("tool call arguments are empty")
        val node = try {
            JSON.readTree(args)
        } catch (e: Exception) {
            throw LlmError.Malformed("tool call arguments are not valid JSON: ${e.message}")
        }
        if (node == null || !node.isObject) {
            throw LlmError.Malformed("tool call arguments are not a JSON object")
        }
    }

    private fun mapThrowable(e: Throwable, attempts: Int): LlmError {
        if (e is LlmError) return e
        // Contract: TLS handshake/certificate failure is its own error and is never retried.
        if (isTlsFailure(e)) return LlmError.Tls(detail(e))
        if (isTimeout(e)) return LlmError.Timeout()
        if (e is OpenAIServiceException) return LlmError.Http(e.statusCode(), errorBodyText(e), attempts)
        if (e is SseException || e is OpenAIInvalidDataException) return LlmError.Malformed(detail(e))
        if (hasCause<com.fasterxml.jackson.core.JsonProcessingException>(e)) {
            return LlmError.Malformed(detail(e))
        }
        if (isIoFailure(e)) {
            // Reaching here means no 2xx stream was opened (status/headers failed).
            return LlmError.Truncated(detail(e))
        }
        return LlmError.Malformed(detail(e))
    }


    private fun errorBodyText(e: OpenAIServiceException): String {
        val body = e.body()
        return runCatching { body.convert(String::class.java) }.getOrNull()
            ?: runCatching { body.convert(Any::class.java).toString() }.getOrNull()
            ?: body.toString()
    }

    private fun retryAfterMs(headers: Headers): Long? {
        val raw = headers.names().firstOrNull { it.equals("Retry-After", ignoreCase = true) }
            ?.let { headers.values(it).firstOrNull() }
            ?: return null
        val seconds = raw.trim().toLongOrNull() ?: return null
        return (seconds * 1000L).coerceAtMost(RetryPolicy.RETRY_AFTER_CAP_MS)
    }

    private fun sleepInterruptibly(ms: Long, deadlineNanos: Long) {
        val remaining = (deadlineNanos - System.nanoTime()) / 1_000_000L
        // Contract: if the remaining whole-call deadline cannot cover the next back-off,
        // fail with Timeout instead of sleeping.
        if (remaining <= ms) throw LlmError.Timeout()
        try {
            Thread.sleep(ms)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw LlmError.Cancelled()
        }
    }


    private inline fun <reified T : Throwable> hasCause(e: Throwable): Boolean {
        var t: Throwable? = e
        while (t != null) {
            if (t is T) return true
            t = t.cause
        }
        return false
    }

    private fun isTlsFailure(e: Throwable): Boolean =
        hasCause<javax.net.ssl.SSLException>(e) ||
            hasCause<java.security.cert.CertificateException>(e)

    private fun isTimeout(e: Throwable): Boolean =
        hasCause<SocketTimeoutException>(e) ||
            hasCause<InterruptedIOException>(e) ||
            hasCause<java.util.concurrent.TimeoutException>(e)

    private fun isIoFailure(e: Throwable): Boolean =
        hasCause<java.io.IOException>(e) || hasCause<java.io.UncheckedIOException>(e)

    private fun detail(e: Throwable): String {
        val parts = mutableListOf<String>()
        var t: Throwable? = e
        var guard = 0
        while (t != null && guard++ < 6) {
            parts += "${t.javaClass.simpleName}: ${t.message}"
            t = t.cause
        }
        return parts.joinToString(" <- ")
    }

    private companion object {
        val RETRYABLE = setOf(429, 500, 502, 503, 504)

        /** Jackson's JsonMapper is thread-safe once built. */
        val JSON: JsonMapper = JsonMapper.builder().build()
    }
}
