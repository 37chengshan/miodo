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
    /** Whole-call deadline measured from start() (request serialization included) covering ALL attempts, retry back-offs included (connect + headers + full body). If the remaining time cannot cover the next back-off, fail with Timeout instead of sleeping. */
    val timeoutMs: Long = 60_000,
    /**
     * Whether this turn must call a tool rather than answer in prose (`tool_choice: "required"`).
     *
     * VD-1124 a20. Only the screen loop sets it: every step of that loop is supposed to be an action, and a provider
     * that answers with text anyway spends four to six seconds and the turn, and three such answers end the run as
     * MODEL_NO_ACTION (measured on 5560: `turn tool=NoAction` in a five-step task). Chat, plan, writing, vision
     * description and memory calls leave it false: for them a prose answer *is* the answer, and requiring a call
     * would be a behaviour change dressed as a protocol detail.
     *
     * A request with no tools cannot carry the key at all, so this is only meaningful together with [tools].
     */
    val requireToolUse: Boolean = false,
    /**
     * F5C-B3: pass a tool call's arguments through **without** validating them as JSON (`tool_choice`-style leniency).
     *
     * Mika's loop owns argument validation in its tool layer ([com.wangzan101.mika.core.tool.ToolDispatcher] turns an
     * unparsable `argsJson` into an `invalid_arguments` result the model reads and corrects on its next turn). A
     * transport that refuses the whole reply instead kills the run on a recoverable mistake: the measured case is
     * VD01 20261128-121033, screen turn 11 — `BadResponse: tool call … arguments: expected ':'` after ten good steps.
     *
     * Only the Mika path sets it; the old engine keeps the strict check (a malformed reply there is a provider fault
     * this client reports as `Malformed`), and the 64 KiB ceiling applies either way.
     */
    val lenientToolArguments: Boolean = false,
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
    /**
     * Protocol violation. Includes: unparsable body/chunk; invalid UTF-8; wrong JSON types for known fields;
     * tool call lacking id/name, or whose id/name changes across fragments of the same index, or duplicate tool call ids;
     * arguments that are not a string holding exactly one complete JSON object (no trailing data, no duplicate keys);
     * an "error" object inside a 200 stream; any choice delta after finish_reason (only a usage-only "choices": [] chunk and [DONE] may follow);
     * limits exceeded: one SSE line > 1 MiB, whole body > 8 MiB, one tool call's arguments > 64 KiB.
     */
    class Malformed(val detail: String) : LlmError("malformed: $detail")
    /** Stream ended (EOF / connection drop) before any finish_reason was seen. A drop AFTER finish_reason is a success. */
    class Truncated(val detail: String) : LlmError("truncated: $detail")
    /** A finish_reason arrived but no content, no reasoning and no tool calls; or no choices at all. */
    class Empty : LlmError("empty response")
    /**
     * A deadline expired. [phase] says which one, because they are different facts to whoever reads the trace:
     * `total` is the whole-call budget ([ChatRequest.timeoutMs]) running out, `backoff` is a retry that could not
     * fit inside it, `idle` is the provider going silent mid-body, and `first-byte` is headers arriving long
     * before any body. The type stays `Timeout` so every existing catch and retry decision is unchanged; only the
     * message the evidence shows gets the distinction (`Network: timeout (idle)`).
     */
    class Timeout(val phase: String = "total") : LlmError(if (phase == "total") "timeout" else "timeout ($phase)")
    /** TLS handshake / certificate failure. Never retried, never downgraded. */
    class Tls(val detail: String) : LlmError("tls: $detail")
    class Cancelled : LlmError("cancelled")
}

/** Handle for one in-flight call. */
interface PendingTurn {
    /** Blocks until done. Throws LlmError (never other exception types). */
    fun await(): Turn
    /**
     * Idempotent, thread-safe. If cancel() happens before await() has returned, every await() (any thread, any number of calls)
     * throws LlmError.Cancelled within 500 ms and no Turn is ever published. Interrupting a thread blocked in await() counts as cancel().
     * All worker threads/sockets must be released.
     */
    fun cancel()
}

/**
 * Streaming callbacks, delivered on the client's own worker thread while the answer is being read.
 * Both default to doing nothing, so a caller that only wants the final [Turn] passes none of this and
 * an implementation that has nothing to stream needs no extra code.
 *
 * Contract: [onReasoning] receives the pieces in the same order they are appended to
 * [Turn.reasoning] (their concatenation equals it); nothing is delivered after a finish_reason has
 * been seen; a call that is cancelled delivers nothing further.
 *
 * Cancellation is a race, and this is its rule: [PendingTurn.cancel] stops the network call, but a
 * piece already parsed when it runs may still reach the listener. A caller that owns state closes it
 * first and drops late pieces by identity (session: its per-send token and the row's ended state),
 * never by asking the client to retract one.
 *
 * Callbacks run inline on the worker that reads this call's body, so they must return promptly: a
 * listener that awaits the current [PendingTurn], or blocks regardless of interruption, holds that
 * worker and the call's deadline.
 */
interface TurnListener {
    fun onReasoning(piece: String) {}
    fun onText(piece: String) {}
    fun onToolDelta() {}
}

interface ChatClient {
    fun start(request: ChatRequest): PendingTurn

    /**
     * Same as [start] with progress callbacks. The default implementation ignores the listener, so
     * every existing client (and every existing caller) keeps working unchanged.
     */
    fun start(request: ChatRequest, listener: TurnListener): PendingTurn = start(request)
}

/**
 * Retry policy every implementation must follow (tested):
 * - Retry ONLY on 429 / 500 / 502 / 503 / 504, and only before any 2xx body byte was read. Max 2 retries (3 attempts).
 *   attempts == HTTP requests that reached the server; no hidden transport-level retries/follow-ups (OkHttp retryOnConnectionFailure=false). 408 is NOT retried.
 *   Retry-After: integer seconds >= 0 (0 = retry immediately); anything else (HTTP-date, negative, non-numeric, overflow) -> default back-off.
 * - Honour Retry-After (seconds) capped at 2 s; otherwise backoff 200 ms, 400 ms.
 * - Never retry: other 4xx, Timeout, Cancelled, Malformed, Truncated, Tls.
 * - Stream usage may arrive either inside the finish chunk OR in a later chunk with "choices": [] (standard include_usage form); read both.
 * - Never follow redirects (3xx -> LlmError.Http). Authorization header goes only to the configured base URL.
 */
object RetryPolicy { const val MAX_ATTEMPTS = 3; const val RETRY_AFTER_CAP_MS = 2_000L }
