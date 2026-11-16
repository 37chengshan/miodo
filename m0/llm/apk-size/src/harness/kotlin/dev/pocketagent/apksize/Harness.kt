package dev.pocketagent.apksize

import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.StopReason
import dev.pocketagent.llm.ToolSpec
import dev.pocketagent.llm.Turn

/**
 * Shared by the `okhttp` and `sdk` flavors only (added through the flavor source sets),
 * so the `baseline` APK contains no contract types at all.
 *
 * One real call with stream=true, then one with stream=false, against the Mac's OCX proxy.
 * The endpoint is passed in by MainActivity (default 10.0.2.2, see NOTES.md for the proxy's
 * Host-header policy and the loopback workaround used for the on-emulator verification).
 */
object Harness {

    const val API_KEY = "unused"

    private val TAP = ToolSpec(
        name = "tap",
        description = "Tap one element of the current screen by its ref number.",
        parametersJsonSchema =
        """{"type":"object","properties":{"ref":{"type":"integer"},"why":{"type":"string"}},"required":["ref"]}""",
    )

    fun request(model: String, stream: Boolean): ChatRequest = ChatRequest(
        model = model,
        messages = listOf(
            Message.System("You are a smoke test running inside a minified Android app. Answer briefly."),
            Message.User(listOf(Part.Text("Reply with exactly the word pong. Do not call any tool."))),
        ),
        tools = listOf(TAP),
        stream = stream,
        timeoutMs = 90_000,
    )

    fun run(clientName: String, endpoint: String, model: String, client: ChatClient, log: (String) -> Unit) {
        log("client=$clientName endpoint=$endpoint model=$model")
        for (stream in booleanArrayOf(true, false)) {
            val label = if (stream) "stream" else "nonstream"
            val startedAt = System.nanoTime()
            try {
                val turn = client.start(request(model, stream)).await()
                log("$label OK ${summary(turn)} elapsedMs=${elapsedMs(startedAt)}")
            } catch (e: LlmError) {
                // R8 renames exception classes in release builds, so log the contract's stable name.
                log("$label ERR ${errorName(e)}: ${e.message}${httpBody(e)} elapsedMs=${elapsedMs(startedAt)}")
            } catch (t: Throwable) {
                log("$label CRASH ${t.javaClass.name}: ${t.message}")
            }
        }
        log("done client=$clientName")
    }

    private fun errorName(error: LlmError): String = when (error) {
        is LlmError.Http -> "Http"
        is LlmError.Malformed -> "Malformed"
        is LlmError.Truncated -> "Truncated"
        is LlmError.Empty -> "Empty"
        is LlmError.Timeout -> "Timeout"
        is LlmError.Tls -> "Tls"
        is LlmError.Cancelled -> "Cancelled"
    }

    private fun httpBody(error: LlmError): String =
        if (error is LlmError.Http) " body='${error.body.replace("\n", " ").take(160)}'" else ""

    private fun summary(turn: Turn): String {
        val stop = when (val reason = turn.stop) {
            StopReason.ToolUse -> "ToolUse"
            StopReason.EndTurn -> "EndTurn"
            StopReason.MaxTokens -> "MaxTokens"
            StopReason.ContentFilter -> "ContentFilter"
            is StopReason.Unknown -> "Unknown:${reason.raw}"
        }
        val tools = turn.toolCalls.joinToString(",") { "${it.name}(${it.argumentsJson})" }.ifEmpty { "none" }
        val usage = turn.usage?.let {
            "in=${it.inputTokens},out=${it.outputTokens},cached=${it.cachedInputTokens},reasoning=${it.reasoningTokens}"
        } ?: "none"
        return "stop=$stop tools=[$tools] usage=($usage) attempts=${turn.attempts} " +
            "textLen=${turn.text?.length ?: -1} reasoningLen=${turn.reasoning?.length ?: -1}"
    }

    private fun elapsedMs(startedAt: Long): Long = (System.nanoTime() - startedAt) / 1_000_000
}
