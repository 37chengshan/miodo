package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.model.StreamingChatModel
import com.wangzan101.mika.core.model.ToolSpec as MikaToolSpec
import com.wangzan101.mika.core.model.Usage as MikaUsageType
import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.Message as WireMessage
import dev.pocketagent.llm.Part as WirePart
import dev.pocketagent.llm.StopReason as WireStop
import dev.pocketagent.llm.ToolCall as WireToolCall
import dev.pocketagent.llm.ToolSpec as WireToolSpec
import dev.pocketagent.llm.Turn as WireTurn
import dev.pocketagent.llm.TurnListener
import java.util.Base64
import kotlin.coroutines.cancellation.CancellationException

/**
 * F3: the bridge from this repo's [ChatClient] to Mika's [ChatModel].
 *
 * What it must preserve, and why each one is here rather than "handled elsewhere":
 *
 *  - **Roles, tool-call ids, result order.** Mika's [Message]/[Part] maps 1:1 onto [WireMessage]. A tool call keeps
 *    its provider id and its raw `argumentsJson` (never re-encoded, so a provider's own fragment assembly survives),
 *    and every [Part.ToolResult] becomes one `role: tool` message carrying the *same* `tool_call_id`. Mika writes
 *    one tool message per assistant reply with the results in call order; the wire needs that same order, so nothing
 *    is sorted or merged here.
 *  - **Attachment MIME.** [Part.Image] holds base64 plus a MIME string; [WirePart.Image] holds bytes plus the same
 *    string, byte-for-byte. No re-encode, no format sniffing.
 *  - **Thinking depth.** `reasoning_effort` is decided once, in
 *    [ProviderClients][dev.pocketagent.llm.ProviderClients], from `ModelSettings.thinkingDepth`. Adding it again
 *    here would give one request two owners of the same field, and the transport already keeps that field's refusal
 *    memory and its single 400 fallback.
 *  - **One retry layer only.** `ModelCaller` owns logical retries (`RetryPolicy`); this adapter never sleeps, never
 *    re-sends, and therefore cannot multiply an adapter back-off by a loop retry. `ChatRequest.timeoutMs` is the
 *    whole-call budget the transport enforces across its own attempts, so every logical retry starts from a fresh
 *    budget rather than inheriting a half-spent one.
 *  - **Stop.** [cancel] cancels the call in flight. After the loop's coroutine is cancelled no `complete` is reached,
 *    so no request follows a Stop; the transport's own `cancel()` is what guarantees the socket goes away.
 *  - **Effective output only.** [Attempt.firstEffectiveAt] is set by a non-empty text or reasoning piece — never by
 *    an SSE keepalive, a `role`-only delta, an empty `choices: []` usage chunk, or an empty content piece (see
 *    `OkHttpChatClient`, which delivers all of those either not at all or as an empty string). A tool-call fragment
 *    deliberately does *not* start the clock: the listener callback carries no payload, so a provider sending an
 *    empty `tool_calls:[{"index":0}]` packet would otherwise be indistinguishable from real output — that is exactly
 *    the "keepalive counted as the first token" defect the TIME01 fixture exists to catch.
 */
class MikaChatModel(
    private val client: ChatClient,
    /** The provider model id; recorded only. */
    override val name: String,
    private val caps: Capabilities,
    /** Whole-call budget handed to the transport, its own retries included. */
    private val timeoutMs: Long = 60_000,
    /** Whether this client's provider streams SSE. A non-streaming provider is asked for one whole reply. */
    private val streams: Boolean = false,
    /**
     * C1: every visible-text **snapshot** of this call, for the UI's live answer row.
     *
     * A snapshot and not a piece, because that is the contract of [StreamingChatModel.completeStreaming]'s `onText`
     * and what the loop's own preview assigns: a delta here would show the owner only the newest fragment.
     *
     * Nothing is published for an empty piece: the transport delivers one for a `role`-only delta or an empty usage
     * chunk, which is "nothing arrived", not "the text is now empty" (see this class's note on effective output). An
     * abandoned attempt needs no reset either — the next attempt's first snapshot is its own whole text, and a reader
     * that replaces the row's text per snapshot cannot show the two mixed.
     */
    private val onVisibleText: ((String) -> Unit)? = null,
    /** F13: optional live reasoning snapshot/piece callback for streaming Thought rows. */
    private val onReasoningPiece: ((String) -> Unit)? = null,
    /** One row per logical call; [MikaEvidenceBridge] writes it into the model trace. */
    private val onEvent: (MikaTraceEvent) -> Unit = {},
    /**
     * M9: the call's cost, for the usage book. Called exactly once per recorded row, after [onEvent], and given the
     * same object — so an attempt is one entry even when a transport callback and a terminal callback both produced a
     * row (the book deduplicates by attempt id).
     *
     * A separate callback rather than a write inside the adapter: this class's job is the wire translation, and the
     * book is the session's to own (it knows the run and the account). Adding a write here would also give the
     * adapter a store dependency it has no other reason to have.
     */
    private val onUsage: ((MikaTraceEvent) -> Unit)? = null,
    /** Which run, turn and attempt this call belongs to. */
    private val context: () -> MikaRunContext = { MikaRunContext.NONE },
    private val now: () -> Long = System::currentTimeMillis,
) : StreamingChatModel {

    override val capabilities: Capabilities get() = caps

    @Volatile private var inFlight: dev.pocketagent.llm.PendingTurn? = null

    override suspend fun complete(system: String, messages: List<Message>, tools: List<MikaToolSpec>): ModelReply =
        send(system, messages, tools, onText = null)

    override suspend fun completeStreaming(
        system: String, messages: List<Message>, tools: List<MikaToolSpec>, onText: (String) -> Unit,
    ): ModelReply = send(system, messages, tools, onText)

    /** Stops the call in flight; `ModelCaller` then sees the cancellation and the loop ends without another request. */
    fun cancel() {
        inFlight?.cancel()
    }

    private suspend fun send(
        system: String,
        messages: List<Message>,
        tools: List<MikaToolSpec>,
        onText: ((String) -> Unit)?,
    ): ModelReply {
        val where = context()
        val startedAt = now()
        val attempt = Attempt()
        val imageCount = messages.sumOf { m -> m.parts.count { it is Part.Image } }
        val request = ChatRequest(
            model = name,
            messages = toWire(system, messages),
            tools = tools.map { WireToolSpec(it.name, it.description, it.parametersJsonSchema) },
            stream = streams,
            timeoutMs = timeoutMs,
            // F5C: NOT required. `tool_choice: "required"` makes a plain-text final reply impossible, and Mika's loop
            // finishes on exactly that — `AgentLoop.conclude` ends the task when a reply carries text and no call.
            // Forcing the choice left the model with no legal way to hand off: on VD01 20261128-152547 it reasoned
            // "Done. Report." at turn 4 and then called a tool anyway, eleven times, until the step budget ran out.
            // The prompt already says "while the task needs another step, call exactly one tool", which is the
            // instruction this flag was standing in for; the transport must not override the loop's own ending.
            requireToolUse = false,
            // F5C-B3: Mika validates a call's arguments in its tool layer (`invalid_arguments`, which the model reads
            // and corrects next turn). Refusing the whole reply here turned a recoverable mistake into a dead run.
            lenientToolArguments = true,
        )
        val pending = try {
            client.start(request, attempt.listener(onText))
        } catch (e: LlmError) {
            val failure = toMikaError(e)
            record(where, attempt, startedAt, null, failure, cause = e, httpAttempts = attemptsOf(e), imageCount = imageCount)
            throw failure
        }
        inFlight = pending
        val turn: WireTurn = try {
            pending.await()
        } catch (e: LlmError.Empty) {
            // F5C-B2 item 3: a stream that finished having produced nothing is an **empty reply**, not a failure.
            // This is Mika's own behaviour, ported: `OpenAiStream.finish()` throws only when zero chunks arrived, and
            // returns an empty `ModelReply` otherwise; `AgentLoop` then nudges once (`TurnPolicy.afterEmpty`) and
            // keeps going. Our transport throws `Empty` for the same bytes, and mapping that to
            // `ModelError.BadResponse` made the loop treat a spent turn as a dead model — the VD01 runs of
            // 2026-11-28 ended as MODEL_FAILED on turn 5/8 after several good taps.
            val empty = WireTurn(null, null, emptyList(), WireStop.EndTurn, null, attemptsOf(e))
            record(where, attempt, startedAt, toMikaReply(empty), null, turn = empty, imageCount = imageCount)
            return toMikaReply(empty)
        } catch (e: LlmError) {
            val failure = toMikaError(e)
            record(where, attempt, startedAt, null, failure, cause = e, httpAttempts = attemptsOf(e), imageCount = imageCount)
            throw failure
        } catch (e: CancellationException) {
            // A Stop is not a provider fault: no evidence row claims an error, and nothing is retried.
            record(where, attempt, startedAt, null, null, imageCount = imageCount)
            throw e
        } finally {
            inFlight = null
        }
        val reply = toMikaReply(turn)
        record(where, attempt, startedAt, reply, null, turn = turn, imageCount = imageCount)
        return reply
    }

    /**
     * How many HTTP requests a failed call made before giving up.
     *
     * TIME01 exposed this as a hole in the evidence rather than in behaviour: on failure the trace row always said
     * `httpAttempts: 0`, because only a completed [WireTurn] carried the count. A retried 5xx therefore looked like a
     * request that was never made, and "was the provider down, or did we never reach it" was unanswerable from the
     * file. The transport puts the same number on [LlmError.Http]; every other failure kind made no second request
     * (or made none at all), so the default of one is the honest floor for an error that reached the network.
     */
    private fun attemptsOf(e: LlmError): Int = when (e) {
        is LlmError.Http -> e.attempts
        // A timeout, a cut stream or a TLS failure can each happen on the first request or after a refusal; the
        // transport does not report a count for these, and claiming a number it did not measure would be worse than
        // saying "at least one".
        else -> 1
    }

    /**
     * F5C-B2: a failure's trace text — the class **and** what the transport actually said.
     *
     * The class name alone could not explain a run: `BadResponse` is produced by three unrelated facts (a rare HTTP
     * 4xx, a malformed stream, an empty response), and both VD01 runs of 2026-11-28 ended on it with nothing else in
     * the row. The detail is the transport's own text ([LlmError.message]) — `empty response`, `HTTP 400`,
     * `malformed: SSE data is not a JSON object` — which is the fact that tells the three apart.
     *
     * Deliberately **not** [ModelError.message]: that is the sentence the owner reads (`模型返回了无法解析的内容: …`),
     * translated copy rather than evidence, and putting it in the file would make the trace unreadable to the person
     * who debugs from it. The line-point name from [LlmError] is stable and language-free.
     *
     * The text never contains a request body: [LlmError] is built from a status code plus a capped error body, a
     * structural note, or nothing at all. [ModelTrace] runs it through the same redaction as every other field, so a
     * provider echoing a key inside an error cannot reach the file either.
     */
    private fun describeFailure(e: ModelError, cause: LlmError?): String {
        val simple = e::class.simpleName ?: "ModelError"
        // `Malformed`/`Truncated` label their own message with a word that is already in the class name
        // ("malformed: …"), and repeating it in a row read by a person adds nothing.
        val detail = (cause?.message ?: e.message).orEmpty().trim()
            .removePrefix("malformed: ")
            .removePrefix("truncated: ")
        return if (detail.isEmpty()) simple else "$simple: $detail"
    }

    private fun record(
        where: MikaRunContext,
        attempt: Attempt,
        startedAt: Long,
        reply: ModelReply?,
        failure: ModelError?,
        /** What the transport actually threw, for the row's detail; [failure] is its Mika form. */
        cause: LlmError? = null,
        turn: WireTurn? = null,
        httpAttempts: Int = 0,
        imageCount: Int = 0,
    ) {
        val calls = reply?.parts.orEmpty().filterIsInstance<Part.ToolCall>()
        val event = MikaTraceEvent(
            runId = where.runId,
            turn = where.turn,
            phase = where.phase,
            attempt = where.attempt,
            model = name,
            // Relative to this call's own start, so a retry's row cannot borrow the previous attempt's clock.
            firstTokenMs = attempt.firstEffectiveAt?.let { it - startedAt },
            durationMs = now() - startedAt,
            reasoning = reply?.parts.orEmpty().filterIsInstance<Part.Thinking>().joinToString("") { it.text }
                .takeIf { it.isNotEmpty() } ?: attempt.reasoning.toString().takeIf { it.isNotEmpty() },
            reply = reply?.parts.orEmpty().filterIsInstance<Part.Text>().joinToString("") { it.text }
                .takeIf { it.isNotEmpty() } ?: attempt.text.toString().takeIf { it.isNotEmpty() },
            toolCalls = calls.map { MikaToolCall(it.id, it.name, it.argsJson) },
            callIds = calls.map { it.id },
            usage = reply?.usage?.let {
                MikaUsage(it.inputTokens, it.outputTokens, it.cachedInputTokens, it.reasoningTokens)
            },
            error = failure?.let { describeFailure(it, cause) },
            httpAttempts = turn?.attempts ?: httpAttempts,
            imageCount = imageCount,
        )
        onEvent(event)
        onUsage?.invoke(event)
    }

    /** What this call actually produced before it finished. */
    private inner class Attempt {
        val text = StringBuilder()
        val reasoning = StringBuilder()

        /** When the first *effective* piece arrived; null means the provider never sent output we could see. */
        var firstEffectiveAt: Long? = null

        private fun mark() {
            if (firstEffectiveAt == null) firstEffectiveAt = now()
        }

        fun listener(onText: ((String) -> Unit)?): TurnListener = object : TurnListener {
            override fun onReasoning(piece: String) {
                // An empty piece is the transport's way of saying "nothing yet"; it is not output.
                if (piece.isEmpty()) return
                mark()
                reasoning.append(piece)
                onReasoningPiece?.invoke(piece)
            }

            override fun onText(piece: String) {
                if (piece.isEmpty()) return
                mark()
                // The transport hands over pieces; this attempt keeps the whole text (the trace's fallback reply is
                // built from it), and the callbacks get the snapshot their contract asks for.
                text.append(piece)
                val snapshot = text.toString()
                onText?.invoke(snapshot)
                onVisibleText?.invoke(snapshot)
            }

            // Deliberately not [mark]: see the class comment on tool-call fragments and empty packets.
            override fun onToolDelta() {}
        }
    }

    private fun toMikaReply(turn: WireTurn): ModelReply {
        val parts = mutableListOf<Part>()
        turn.text?.takeIf { it.isNotEmpty() }?.let { parts += Part.Text(it) }
        turn.reasoning?.takeIf { it.isNotEmpty() }?.let { parts += Part.Thinking(it) }
        turn.toolCalls.forEach { parts += Part.ToolCall(it.id, it.name, it.argumentsJson) }
        val stop = when (turn.stop) {
            WireStop.ToolUse -> com.wangzan101.mika.core.model.StopReason.ToolUse
            WireStop.EndTurn -> com.wangzan101.mika.core.model.StopReason.EndTurn
            WireStop.MaxTokens -> com.wangzan101.mika.core.model.StopReason.MaxTokens
            is WireStop.Unknown, WireStop.ContentFilter -> com.wangzan101.mika.core.model.StopReason.Other
        }
        return ModelReply(parts, stop, turn.usage?.let {
            MikaUsageType(it.inputTokens, it.outputTokens, it.cachedInputTokens, it.reasoningTokens)
        })
    }

    /**
     * Renames types and expands Mika's one-message-per-reply tool results into one wire message per result.
     *
     * A Mika tool message may hold several [Part.ToolResult] (one per call the reply made); Chat Completions needs
     * one message per result, in call order, so they are unrolled here. The grouping is preserved, never reordered.
     */
    private fun toWire(system: String, messages: List<Message>): List<WireMessage> {
        val out = ArrayList<WireMessage>(messages.size + 1)
        if (system.isNotEmpty()) out += WireMessage.System(system)
        for (m in messages) {
            when (m.role) {
                Role.System -> out += WireMessage.System(m.parts.filterIsInstance<Part.Text>().joinToString("") { it.text })
                Role.User -> out += WireMessage.User(m.parts.map(::toWirePart))
                Role.Assistant -> out += WireMessage.Assistant(
                    m.parts.filterIsInstance<Part.Text>().joinToString("") { it.text }.takeIf { it.isNotEmpty() },
                    m.parts.filterIsInstance<Part.ToolCall>().map { WireToolCall(it.id, it.name, it.argsJson) },
                )
                Role.Tool -> m.parts.filterIsInstance<Part.ToolResult>().forEach {
                    out += WireMessage.ToolResult(it.callId, it.content)
                }
            }
        }
        return out
    }

    private fun toWirePart(part: Part): WirePart = when (part) {
        is Part.Text -> WirePart.Text(part.text)
        is Part.Image -> WirePart.Image(Base64.getDecoder().decode(part.pngBase64), part.mime)
        // Only user messages reach here; a thinking part or a call in one is not a thing the wire can carry, so it
        // becomes text rather than being silently dropped.
        is Part.Thinking -> WirePart.Text(part.text)
        is Part.ToolCall -> WirePart.Text(part.argsJson)
        is Part.ToolResult -> WirePart.Text(part.content)
    }

    companion object {
        /**
         * The transport's failure classes as Mika's, which is what decides retry, failover and the user-facing reason.
         *
         * A 429 keeps `retryAfterMs = null` on purpose: the transport has already honoured `Retry-After` for its own
         * attempts, and a second back-off computed from the same header is the multiplication F3 removes.
         */
        fun toMikaError(e: LlmError, model: String = ""): ModelError = when (e) {
            is LlmError.Http -> when (e.code) {
                401, 403 -> ModelError.Auth()
                402 -> ModelError.QuotaExceeded()
                404 -> ModelError.ModelNotFound(model)
                408 -> ModelError.Network(java.io.InterruptedIOException("HTTP 408"))
                413 -> ModelError.ContextTooLong()
                429 -> ModelError.RateLimited(null)
                in 500..599 -> ModelError.Server(e.code)
                else -> ModelError.BadResponse("HTTP ${e.code}")
            }
            is LlmError.Malformed -> ModelError.BadResponse(e.message.orEmpty())
            is LlmError.Truncated -> ModelError.StreamCut()
            is LlmError.Empty -> ModelError.BadResponse("empty response")
            // F5C item 2: keep *which* deadline expired. The trace showed `Network: timeout` for a 34.9 s call and
            // there was no way to tell a whole-call budget from the provider going silent mid-body.
            is LlmError.Timeout -> ModelError.Network(java.io.InterruptedIOException(e.message.orEmpty()))
            is LlmError.Tls -> ModelError.Network(e)
            is LlmError.Cancelled -> ModelError.StreamCut()
        }
    }
}

/**
 * Which run, turn and attempt a call belongs to. F5 fills it from the run it is driving; the defaults keep a test
 * that only exercises the mapping from needing to know about runs.
 */
data class MikaRunContext(
    val runId: String,
    val turn: Int,
    val phase: String,
    val attempt: Int,
) {
    companion object {
        val NONE = MikaRunContext(runId = "", turn = 0, phase = "screen", attempt = 1)
    }
}
