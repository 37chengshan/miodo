package com.wangzan101.mika.core.trace

import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.InferenceRequest
import com.wangzan101.mika.core.model.InferenceProtocol
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.ReportedTokens
import com.wangzan101.mika.core.record.RunEvent
import com.wangzan101.mika.core.record.RunSink
import com.wangzan101.mika.core.tool.Verb
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * MIKA-01 port note: upstream drives the OpenTelemetry span writer from this seam. The writer needs
 * `io.opentelemetry.proto` and protobuf-lite, neither of which is in this repo's offline Gradle cache, so the port keeps the
 * seam and its call shapes but not the span files (see UPSTREAM.md). Run records still flow through [event] because
 * `AgentLoop` subscribes every RunSink here to its own event bus; only the `.pb` trace archive is absent.
 */
class RunTrace internal constructor() : RunSink {
    override fun event(e: RunEvent) {}

    internal suspend fun modelCall(
        step: Int, model: ChatModel, verb: (String?) -> Verb?, change: String?, messages: List<Message>, block: suspend () -> ModelReply,
    ): ModelReply {
        val scope = TraceCall(this, step, model, verb, change, messages)
        return withContext(scope) { block() }
    }

    internal fun toolStarted(step: Int, name: String, callId: String, start: Long) {}

    internal fun begin(
        call: TraceCall, body: JsonObject, messages: List<Message>, start: Long = System.currentTimeMillis(), provider: String,
        protocol: InferenceProtocol,
    ): TraceCall.Attempt? = null

    internal fun httpStatus(attempt: TraceCall.Attempt, code: Int) {}
}

/** Exists only in the main loop model invocation, including the adapter's own retry loop. */
internal class TraceCall(
    val run: RunTrace, val step: Int, val model: ChatModel, val verb: (String?) -> Verb?, change: String?, private val messages: List<Message> = emptyList(),
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<TraceCall>
    private var pendingChange = change
    fun takeChange(): String? = pendingChange.also { pendingChange = null }

    internal class Attempt(private val protocol: InferenceProtocol) {
        fun httpStatus(code: Int) {}

        @Volatile var usage: ReportedTokens? = null
            private set

        fun packet(data: String) {
            // Most SSE events are text deltas. Escaped keys still need JSON decoding.
            if (data.firstOrNull { !it.isWhitespace() } != '{') return
            if ("usage" !in data && "\\u" !in data) return
            val packet = try { Json.parseToJsonElement(data) as? JsonObject } catch (_: IllegalArgumentException) { null }
            val next = packet?.let(protocol::usageIn) ?: return
            val prev = usage
            usage = ReportedTokens(next.input ?: prev?.input, next.output ?: prev?.output, next.cached ?: prev?.cached)
        }
    }

    fun sending(req: InferenceRequest): Attempt? {
        begin(req.payload, messages, req.provider, req.protocol) ?: return null
        return Attempt(req.protocol)
    }

    fun finish(status: String, reply: ModelReply?) {}

    fun begin(
        body: JsonObject, messages: List<Message>, provider: String = "openai_compatible",
        protocol: InferenceProtocol = InferenceProtocol.Responses,
    ) = run.begin(this, body, messages, provider = provider, protocol = protocol)
}
