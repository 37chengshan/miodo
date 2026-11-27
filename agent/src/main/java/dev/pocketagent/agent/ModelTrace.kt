package dev.pocketagent.agent

import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.BitmapFactory
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.ToolCall
import dev.pocketagent.llm.Turn
import dev.pocketagent.llm.TurnListener
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject

/** App-private diagnostic trace, available only in a debuggable app. */
class ModelTrace internal constructor(private val file: File, val runId: String) {
    private val turns = AtomicInteger()
    private val secrets = CopyOnWriteArraySet<String>()

    internal fun redactCredential(value: String) {
        if (value.isNotBlank()) secrets.add(value)
    }

    internal fun begin(phase: String, request: ChatRequest): Attempt =
        Attempt(phase, request, turns.incrementAndGet())

    internal inner class Attempt(
        private val phase: String,
        private val request: ChatRequest,
        private val number: Int,
    ) : TurnListener {
        private val started = System.nanoTime()
        private val first = AtomicLong(-1)
        private val partialReasoning = StringBuilder()
        private val partialText = StringBuilder()

        private fun emitted() {
            first.compareAndSet(-1, elapsedMs())
        }

        private fun elapsedMs(): Long = (System.nanoTime() - started) / 1_000_000

        override fun onReasoning(piece: String) {
            if (piece.isNotEmpty()) emitted()
            synchronized(partialReasoning) { partialReasoning.append(piece) }
        }

        override fun onText(piece: String) {
            if (piece.isNotEmpty()) emitted()
            synchronized(partialText) { partialText.append(piece) }
        }

        override fun onToolDelta() = emitted()

        fun finish(turn: Turn?, failure: Throwable? = null) {
            val elapsed = elapsedMs()
            runCatching {
                val line = JSONObject().apply {
                    put("runId", scrub(runId)); put("phase", phase); put("turn", number)
                    put("model", scrub(request.model)); put("stream", request.stream)
                    put("messages", JSONArray(request.messages.map(::message)))
                    put("tools", JSONArray(request.tools.map { scrub(it.name) }))
                    put("reasoning", scrub(turn?.reasoning ?: synchronized(partialReasoning) { partialReasoning.toString() }))
                    put("reply", scrub(turn?.text ?: synchronized(partialText) { partialText.toString() }))
                    put("toolCalls", JSONArray(turn?.toolCalls.orEmpty().map(::tool)))
                    put("durationMs", elapsed)
                    val tokenTime = first.get().takeIf { it >= 0 } ?: elapsed.takeIf {
                        !request.stream && turn != null &&
                            (!turn.text.isNullOrEmpty() || !turn.reasoning.isNullOrEmpty() || turn.toolCalls.isNotEmpty())
                    }
                    put("firstTokenMs", tokenTime ?: JSONObject.NULL)
                    if (failure != null) put("error", failure.javaClass.simpleName)
                }.toString() + "\n"
                append(line)
            }
        }
    }

    /**
     * F3: one row written by the Mika adapter.
     *
     * A separate writer rather than a reuse of [Attempt]: the loop's attempt tracker measures from outside the
     * transport, while the adapter knows which piece of output actually arrived first (a keepalive is not one). Both
     * land in the same `model-trace.jsonl` and both carry `runId`/`turn`/`attempt`, so the file's existing reader —
     * and `adb exec-out run-as … cat files/model-trace.jsonl` in the evidence flow — keeps working unchanged.
     */
    internal fun mika(phase: String, event: dev.pocketagent.agent.mika.MikaTraceEvent) {
        runCatching {
            val line = JSONObject().apply {
                put("runId", scrub(event.runId.ifEmpty { runId }))
                put("phase", scrub(event.phase.ifEmpty { phase }))
                put("turn", event.turn)
                put("attempt", event.attempt)
                put("model", scrub(event.model))
                put("firstTokenMs", event.firstTokenMs ?: JSONObject.NULL)
                put("durationMs", event.durationMs)
                put("reasoning", scrub(event.reasoning.orEmpty()))
                put("reply", scrub(event.reply.orEmpty()))
                put("toolCalls", JSONArray(event.toolCalls.map { call ->
                    JSONObject().put("id", scrub(call.id)).put("name", scrub(call.name))
                        .put("arguments", scrub(call.argumentsJson))
                }))
                put("callIds", JSONArray(event.callIds.map { scrub(it) }))
                event.usage?.let { usage ->
                    put("usage", JSONObject().apply {
                        put("inputTokens", usage.inputTokens)
                        put("outputTokens", usage.outputTokens)
                        put("cachedInputTokens", usage.cachedInputTokens)
                        put("reasoningTokens", usage.reasoningTokens)
                    })
                }
                if (event.error != null) put("error", scrub(event.error))
                put("httpAttempts", event.httpAttempts)
            }.toString() + "\n"
            append(line)
        }
    }

    /** One line into the run's file, rotating it once at [MAX_BYTES] exactly as the pre-F3 writer did. */
    private fun append(line: String) {
        synchronized(fileLock) {
            file.parentFile?.mkdirs()
            val bytes = line.toByteArray(Charsets.UTF_8)
            if (file.length() > 0L && file.length() + bytes.size > MAX_BYTES) {
                val previous = File(file.parentFile, "${file.name}.1")
                if (previous.exists()) previous.delete()
                if (!file.renameTo(previous)) file.writeText("")
            }
            file.appendBytes(bytes)
        }
    }

    private fun message(value: Message): JSONObject = JSONObject().apply {
        when (value) {
            is Message.System -> { put("role", "system"); put("text", scrub(value.text)) }
            is Message.User -> {
                put("role", "user")
                put("parts", JSONArray(value.parts.map { part ->
                    when (part) {
                        is Part.Text -> JSONObject().put("text", scrub(part.text))
                        is Part.Image -> JSONObject().apply {
                            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            runCatching { BitmapFactory.decodeByteArray(part.bytes, 0, part.bytes.size, bounds) }
                            put("image", JSONObject().put("width", bounds.outWidth).put("height", bounds.outHeight))
                        }
                    }
                }))
            }
            is Message.Assistant -> {
                put("role", "assistant"); put("text", value.text?.let(::scrub) ?: JSONObject.NULL)
                put("toolCalls", JSONArray(value.toolCalls.map(::tool)))
            }
            is Message.ToolResult -> {
                put("role", "tool"); put("toolCallId", scrub(value.toolCallId)); put("text", scrub(value.content))
            }
        }
    }

    private fun tool(call: ToolCall): JSONObject = JSONObject().put("id", scrub(call.id))
        .put("name", scrub(call.name)).put("arguments", scrub(call.argumentsJson))

    internal fun scrub(raw: String): String {
        var value = raw
        for (secret in secrets) value = value.replace(secret, "[redacted]")
        value = urlWithQuery.replace(value) { match -> match.value.substringBefore('?') }
        value = dataImage.replace(value, "[image]")
        value = credentialField.replace(value) { match -> match.groupValues[1] + "[redacted]" }
        value = bearer.replace(value, "Bearer [redacted]")
        return apiToken.replace(value, "[redacted]")
    }

    companion object {
        private const val MAX_BYTES = 5L * 1024 * 1024
        private val fileLock = Any()
        private val urlWithQuery = Regex("""https?://[^\s"<>?]+\?[^\s"<>]*""", RegexOption.IGNORE_CASE)
        private val dataImage = Regex("""data:image/[^;,\s]+;base64,[A-Za-z0-9+/=]+""", RegexOption.IGNORE_CASE)
        private val credentialField = Regex("""(?i)((?:authorization|(?:api[-_ ]?)?key|access[_-]?token|password|secret)["']?\s*[:=]\s*["']?)(?:bearer\s+)?[^"';,}\s]+""")
        private val bearer = Regex("""\bBearer\s+[^"\s,]+""", RegexOption.IGNORE_CASE)
        private val apiToken = Regex("""\b(?:sk|ghp|github_pat|xoxb|xoxp)[-_][A-Za-z0-9_-]{8,}""")

        internal fun forRun(context: Context, runId: String): ModelTrace? =
            if (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) null
            else ModelTrace(File(context.filesDir, "model-trace.jsonl"), runId)
    }
}
