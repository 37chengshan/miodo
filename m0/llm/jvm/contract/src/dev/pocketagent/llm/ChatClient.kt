package dev.pocketagent.llm

/**
 * M0-D adapter contract (owned by the coordinator; workers must not change it without asking).
 * Blocking API so both a hand-written OkHttp client and an SDK client can implement it without coroutines.
 * One provider family only: OpenAI-compatible Chat Completions.
 */

data class ToolSpec(val name: String, val description: String, val parametersJsonSchema: String)

sealed interface Part {
    data class Text(val text: String) : Part
    /** Sent as an image_url content part: data:<mime>;base64,<bytes>. */
    data class Image(val bytes: ByteArray, val mime: String = "image/jpeg") : Part
}

data class ToolCall(val id: String, val name: String, val argumentsJson: String)

sealed interface Message {
    data class System(val text: String) : Message
    data class User(val parts: List<Part>) : Message
    /** Reasoning is NOT replayed to the server (M0-D recording showed the server accepts its absence). */
    data class Assistant(val text: String?, val toolCalls: List<ToolCall>) : Message
    data class ToolResult(val toolCallId: String, val content: String) : Message
}

data class ChatRequest(
    val model: String,
    val messages: List<Message>,
    val tools: List<ToolSpec>,
    val stream: Boolean,
    /** Whole-call deadline covering ALL attempts, retry back-offs included (connect + headers + full body). If the remaining time cannot cover the next back-off, fail with Timeout instead of sleeping. */
    val timeoutMs: Long = 60_000,
)

sealed interface StopReason {
    data object ToolUse : StopReason      // "tool_calls" (also legacy "function_call")
    data object EndTurn : StopReason      // "stop"
    data object MaxTokens : StopReason    // "length"
    data object ContentFilter : StopReason // "content_filter"
    /** Any other value, including a missing/null finish_reason in a NON-stream response (raw = ""). Callers must treat it as NOT success. */
    data class Unknown(val raw: String) : StopReason
}

data class Usage(val inputTokens: Int, val outputTokens: Int, val cachedInputTokens: Int, val reasoningTokens: Int)

data class Turn(
    val text: String?,            // null when the model sent no content
    val reasoning: String?,       // stream: concatenated delta.reasoning / delta.reasoning_content; non-stream: message.reasoning(_content) or reasoning_details[].summary joined by "\n"
    val toolCalls: List<ToolCall>, // in index order; arguments are raw JSON text, validated to be a JSON object
    val stop: StopReason,
    val usage: Usage?,            // null if the server sent none
    val attempts: Int,            // HTTP requests made for this call (1 = no retry)
)

sealed class LlmError(message: String) : Exception(message) {
    /** Non-2xx after retries are exhausted (or immediately for non-retryable codes). */
    class Http(val code: Int, val body: String, val attempts: Int) : LlmError("HTTP $code")
    /** Body or a chunk could not be parsed, or a tool call's arguments are not a JSON object, or a tool call lacks id/name. */
    class Malformed(val detail: String) : LlmError("malformed: $detail")
    /** Stream ended (EOF / connection drop) before any finish_reason was seen. */
    class Truncated(val detail: String) : LlmError("truncated: $detail")
    /** A finish_reason arrived but no content, no reasoning and no tool calls; or no choices at all. */
    class Empty : LlmError("empty response")
    class Timeout : LlmError("timeout")
    /** TLS handshake / certificate failure. Never retried, never downgraded. */
    class Tls(val detail: String) : LlmError("tls: $detail")
    class Cancelled : LlmError("cancelled")
}

/** Handle for one in-flight call. */
interface PendingTurn {
    /** Blocks until done. Throws LlmError (never other exception types). */
    fun await(): Turn
    /** Idempotent. After cancel(), await() must throw LlmError.Cancelled within 500 ms. */
    fun cancel()
}

interface ChatClient {
    fun start(request: ChatRequest): PendingTurn
}

/**
 * Retry policy every implementation must follow (tested):
 * - Retry ONLY on 429 / 500 / 502 / 503 / 504, and only before any 2xx body byte was read. Max 2 retries (3 attempts).
 * - Honour Retry-After (seconds) capped at 2 s; otherwise backoff 200 ms, 400 ms.
 * - Never retry: other 4xx, Timeout, Cancelled, Malformed, Truncated, Tls.
 * - Stream usage may arrive either inside the finish chunk OR in a later chunk with "choices": [] (standard include_usage form); read both.
 * - Never follow redirects (3xx -> LlmError.Http). Authorization header goes only to the configured base URL.
 */
object RetryPolicy { const val MAX_ATTEMPTS = 3; const val RETRY_AFTER_CAP_MS = 2_000L }
