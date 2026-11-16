package dev.pocketagent.llm.conformance

import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.ToolCall
import dev.pocketagent.llm.ToolSpec
import org.json.JSONObject
import java.nio.charset.StandardCharsets.UTF_8

/**
 * Builds the ChatRequest a case asks for. Presets are defined in cases.json under "requests".
 * Implementation-agnostic: only the contract types are used.
 */
internal class RequestFactory(private val oracle: Oracle) {

    fun build(spec: CaseSpec): ChatRequest = when (val preset = spec.requestPreset) {
        "REQ_SIMPLE" -> ChatRequest(
            model = "m",
            messages = listOf(Message.System("sys"), Message.User(listOf(Part.Text("hi")))),
            tools = listOf(TAP),
            stream = spec.stream,
            timeoutMs = spec.timeoutMs,
        )

        "REQ_TWO_TURN" -> mappedRecordedRequest(spec)

        "REQ_IMAGE" -> ChatRequest(
            model = "m",
            messages = listOf(
                Message.System("sys"),
                Message.User(listOf(Part.Text("look"), Part.Image(ByteArray(64) { it.toByte() }, "image/jpeg"))),
            ),
            tools = listOf(TAP),
            stream = spec.stream,
            timeoutMs = spec.timeoutMs,
        )

        else -> error("case '${spec.id}' uses unknown request preset '$preset'")
    }

    /** REQ_TWO_TURN: the exact messages and tools of the recorded two-turn request, mapped to contract types. */
    private fun mappedRecordedRequest(spec: CaseSpec): ChatRequest {
        val document = JSONObject(oracle.fixture("recorded/t2-stream-after-toolresult.request.json").readText(UTF_8))
        val messages = document.getJSONArray("messages")
        val mappedMessages = (0 until messages.length()).map { index ->
            val message = messages.getJSONObject(index)
            when (val role = message.getString("role")) {
                "system" -> Message.System(message.getString("content"))
                "user" -> Message.User(listOf(Part.Text(message.getString("content"))))
                "assistant" -> Message.Assistant(
                    text = message.stringOrNull("content"),
                    toolCalls = message.optJSONArray("tool_calls")?.let { calls ->
                        (0 until calls.length()).map { callIndex ->
                            val call = calls.getJSONObject(callIndex)
                            val function = call.getJSONObject("function")
                            ToolCall(
                                id = call.getString("id"),
                                name = function.getString("name"),
                                argumentsJson = function.getString("arguments"),
                            )
                        }
                    } ?: emptyList(),
                )
                "tool" -> Message.ToolResult(message.getString("tool_call_id"), message.getString("content"))
                else -> error("recorded fixture uses unsupported role '$role'")
            }
        }
        val tools = document.getJSONArray("tools")
        val mappedTools = (0 until tools.length()).map { index ->
            val function = tools.getJSONObject(index).getJSONObject("function")
            ToolSpec(
                name = function.getString("name"),
                description = function.getString("description"),
                parametersJsonSchema = function.getJSONObject("parameters").toString(),
            )
        }
        return ChatRequest(
            model = document.getString("model"),
            messages = mappedMessages,
            tools = mappedTools,
            stream = spec.stream,
            timeoutMs = spec.timeoutMs,
        )
    }

    private companion object {
        val TAP = ToolSpec(
            name = "tap",
            description = "Tap one element of the current screen by its ref number.",
            parametersJsonSchema =
            """{"type":"object","properties":{"ref":{"type":"integer"},"why":{"type":"string"}},"required":["ref"]}""",
        )
    }
}
