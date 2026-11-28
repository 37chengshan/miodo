package dev.pocketagent.llm.anthropic

import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.PendingTurn
import dev.pocketagent.llm.StopReason
import dev.pocketagent.llm.ToolCall
import dev.pocketagent.llm.ToolSpec
import dev.pocketagent.llm.Turn
import dev.pocketagent.llm.Usage
import dev.pocketagent.llm.http.DEFAULT_WIRE_CLIENT
import dev.pocketagent.llm.http.WireClient
import dev.pocketagent.llm.http.WireProtocol
import dev.pocketagent.llm.http.abbreviate
import dev.pocketagent.llm.http.arrayOrNull
import dev.pocketagent.llm.http.at
import dev.pocketagent.llm.http.intOrNull
import dev.pocketagent.llm.http.objectOrNull
import dev.pocketagent.llm.http.rejectErrorObject
import dev.pocketagent.llm.http.redactSecret
import dev.pocketagent.llm.http.requireToolArguments
import dev.pocketagent.llm.http.stringOrNull
import dev.pocketagent.llm.okhttp.StrictJson
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.util.Base64

/**
 * Anthropic Messages adapter: `POST {base}/v1/messages`, `x-api-key` + `anthropic-version`, a
 * top-level `system` field and a mandatory `max_tokens`. Replies map to the same [Turn],
 * [StopReason] and [LlmError] the OpenAI adapter produces, and the transport is the shared
 * [WireClient] (same retry policy, deadline, cancellation and error mapping).
 *
 * Non-stream only: the planner needs one plain-text reply.
 */
class AnthropicChatClient(
    baseUrl: String,
    apiKey: String,
    maxTokens: Int = DEFAULT_MAX_TOKENS,
    http: OkHttpClient = DEFAULT_WIRE_CLIENT,
    /**
     * The owner's thinking level for this model, in [dev.pocketagent.model.ReasoningCatalog.wire] form, or null to send
     * no thinking field at all (the server's default, which is what every build before M5 sent).
     *
     * `none` switches thinking off explicitly; a named level becomes `output_config.effort`; a `budget:<n>` value
     * becomes `thinking.budget_tokens` with `thinking.type = enabled`.
     */
    reasoningLevel: String? = null,
) : ChatClient {

    private val inner = WireClient(baseUrl, AnthropicProtocol(apiKey, maxTokens, reasoningLevel), http)

    override fun start(request: ChatRequest): PendingTurn = inner.start(request)
}

const val DEFAULT_MAX_TOKENS = 1024

/**
 * The completion cap while thinking is on.
 *
 * Thinking tokens are billed out of `max_tokens` (the Messages API has no separate budget for them), so the planner's
 * 1024-token cap would be spent before the answer; Mika raises it to 16 000 for exactly this reason
 * (`THINKING_MAX_TOKENS`, AnthropicModel.kt:372).
 */
const val THINKING_MAX_TOKENS = 16_000

internal class AnthropicProtocol(
    private val apiKey: String,
    maxTokens: Int = DEFAULT_MAX_TOKENS,
    /** See [AnthropicChatClient]; null sends no `thinking` field. */
    private val reasoningLevel: String? = null,
) : WireProtocol {

    init {
        require(maxTokens > 0) { "maxTokens must be positive" }
    }

    /** The thinking fields this request carries; null when the owner picked nothing or the value is unusable. */
    private val thinking: dev.pocketagent.model.ReasoningWire.AnthropicThinking? =
        dev.pocketagent.model.ReasoningWire.anthropicThinking(reasoningLevel)

    /**
     * The cap to send: a thinking request needs room for its own tokens before the answer, and 16k is Mika's own
     * number for that case. A caller that already asked for more keeps its own value — this only raises the floor.
     */
    private val cap: Int = when {
        thinking != null && thinking.off.not() && maxTokens < THINKING_MAX_TOKENS -> THINKING_MAX_TOKENS
        else -> maxTokens
    }

    override fun endpointPath(model: String): String = "v1/messages"

    override fun redact(text: String): String = redactSecret(text, apiKey)

    override fun applyHeaders(builder: Request.Builder) {
        if (apiKey.isNotBlank()) builder.header("x-api-key", apiKey)
        builder.header("anthropic-version", API_VERSION)
    }

    override fun encode(request: ChatRequest): String {
        val body = JSONObject()
        body.put("model", request.model)
        body.put("max_tokens", cap)
        body.put("stream", false)
        val (system, messages) = encodeMessages(request.messages)
        if (system != null) body.put("system", system)
        body.put("messages", messages)
        if (request.tools.isNotEmpty()) body.put("tools", encodeTools(request.tools))
        when {
            thinking == null -> Unit
            thinking.off -> body.put("thinking", JSONObject().put("type", "disabled"))
            thinking.budgetTokens != null -> body.put(
                "thinking",
                // `enabled` + a budget is the documented pre-adaptive form; this adapter sends one plain message and
                // does not replay thinking blocks (they are not part of the wire contract here).
                JSONObject().put("type", "enabled").put("budget_tokens", thinking.budgetTokens),
            )
            else -> {
                // Mika's adaptive form: an effort tier plus summarized display. `effort` is the ladder's own word.
                body.put("thinking", JSONObject().put("type", "adaptive").put("display", "summarized"))
                body.put("output_config", JSONObject().put("effort", thinking.effort))
            }
        }
        return body.toString()
    }

    override fun parse(payload: String, attempts: Int): Turn {
        StrictJson.requireDocument(payload, "response body", ::redact)
        val root = try {
            JSONObject(payload)
        } catch (e: JSONException) {
            throw LlmError.Malformed("response body is not a JSON object: ${abbreviate(redact(payload))}")
        }
        rejectErrorObject(root, ::redact)
        val blocks = arrayOrNull(root, "content", "response") ?: return finish(root, null, null, emptyList(), attempts)

        val text = StringBuilder()
        var textSeen = false
        val reasoning = StringBuilder()
        var reasoningSeen = false
        val toolCalls = ArrayList<ToolCall>()
        val seenIds = HashSet<String>()
        for (index in 0 until blocks.length()) {
            val path = at("response.content", index)
            val block = blocks.opt(index) as? JSONObject
                ?: throw LlmError.Malformed("$path is not an object")
            when (stringOrNull(block, "type", path)) {
                "text" -> {
                    val piece = stringOrNull(block, "text", path) ?: ""
                    if (piece.isNotEmpty()) {
                        text.append(piece)
                        textSeen = true
                    }
                }

                "thinking" -> {
                    val piece = stringOrNull(block, "thinking", path) ?: ""
                    if (piece.isNotEmpty()) {
                        reasoning.append(piece)
                        reasoningSeen = true
                    }
                }

                "tool_use" -> {
                    val id = stringOrNull(block, "id", path)?.takeIf { it.isNotEmpty() }
                        ?: throw LlmError.Malformed("$path has no id")
                    if (!seenIds.add(id)) throw LlmError.Malformed("duplicate tool call id '$id'")
                    val name = stringOrNull(block, "name", path)?.takeIf { it.isNotEmpty() }
                        ?: throw LlmError.Malformed("$path has no name")
                    val input = objectOrNull(block, "input", path)
                        ?: throw LlmError.Malformed("$path has no input object")
                    val arguments = input.toString()
                    requireToolArguments(id, arguments, ::redact)
                    toolCalls.add(ToolCall(id, name, arguments))
                }

                null -> throw LlmError.Malformed("$path has no type")
                // Unknown block types (server-side tool results, redacted thinking) carry nothing a
                // Turn can use; they are skipped rather than guessed at.
                else -> Unit
            }
        }
        return finish(
            root = root,
            text = if (textSeen) text.toString() else null,
            reasoning = if (reasoningSeen) reasoning.toString() else null,
            toolCalls = toolCalls,
            attempts = attempts,
        )
    }

    private fun finish(root: JSONObject, text: String?, reasoning: String?, toolCalls: List<ToolCall>, attempts: Int): Turn {
        if (text == null && reasoning == null && toolCalls.isEmpty()) throw LlmError.Empty()
        val raw = stringOrNull(root, "stop_reason", "response")
        val stop = if (raw.isNullOrEmpty()) StopReason.Unknown("") else stopReason(raw)
        val usage = objectOrNull(root, "usage", "response")?.let {
            val cached = intOrNull(it, "cache_read_input_tokens", "usage") ?: 0
            val created = intOrNull(it, "cache_creation_input_tokens", "usage") ?: 0
            // Anthropic reports the uncached part separately; the Turn contract counts every input
            // token, so the prompt total is input + cache read + cache created.
            Usage(
                inputTokens = (intOrNull(it, "input_tokens", "usage") ?: 0) + cached + created,
                outputTokens = intOrNull(it, "output_tokens", "usage") ?: 0,
                cachedInputTokens = cached,
                reasoningTokens = 0,
            )
        }
        return Turn(text, reasoning, toolCalls, stop, usage, attempts)
    }

    private fun encodeMessages(messages: List<Message>): Pair<String?, JSONArray> {
        var system: String? = null
        val out = JSONArray()
        for (message in messages) {
            val role: String
            val blocks: JSONArray
            when (message) {
                is Message.System -> {
                    system = if (system == null) message.text else "$system\n\n${message.text}"
                    continue
                }

                is Message.User -> {
                    role = "user"
                    blocks = JSONArray()
                    for (part in message.parts) {
                        blocks.put(
                            when (part) {
                                is Part.Text -> JSONObject().put("type", "text").put("text", part.text)
                                is Part.Image -> JSONObject().put("type", "image").put(
                                    "source",
                                    JSONObject()
                                        .put("type", "base64")
                                        .put("media_type", part.mime)
                                        .put("data", Base64.getEncoder().encodeToString(part.bytes)),
                                )
                            },
                        )
                    }
                }

                is Message.Assistant -> {
                    role = "assistant"
                    blocks = JSONArray()
                    if (!message.text.isNullOrEmpty()) {
                        blocks.put(JSONObject().put("type", "text").put("text", message.text))
                    }
                    for (call in message.toolCalls) {
                        StrictJson.requireObject(call.argumentsJson, "tool call ${call.id} arguments")
                        blocks.put(
                            JSONObject()
                                .put("type", "tool_use")
                                .put("id", call.id)
                                .put("name", call.name)
                                .put("input", JSONObject(call.argumentsJson)),
                        )
                    }
                }

                is Message.ToolResult -> {
                    role = "user"
                    blocks = JSONArray().put(
                        JSONObject()
                            .put("type", "tool_result")
                            .put("tool_use_id", message.toolCallId)
                            .put("content", message.content),
                    )
                }
            }
            if (blocks.length() == 0) continue
            // The API wants alternating roles; adjacent turns of one role are one message.
            val last = if (out.length() == 0) null else out.opt(out.length() - 1) as? JSONObject
            if (last != null && last.optString("role") == role) {
                val content = last.getJSONArray("content")
                for (i in 0 until blocks.length()) content.put(blocks.get(i))
            } else {
                out.put(JSONObject().put("role", role).put("content", blocks))
            }
        }
        return system to out
    }

    private fun encodeTools(tools: List<ToolSpec>): JSONArray = JSONArray().apply {
        for (tool in tools) {
            put(
                JSONObject()
                    .put("name", tool.name)
                    .put("description", tool.description)
                    .put("input_schema", schema(tool)),
            )
        }
    }

    private fun schema(tool: ToolSpec): JSONObject = try {
        JSONObject(tool.parametersJsonSchema)
    } catch (e: JSONException) {
        throw LlmError.Malformed(
            "tool '${tool.name}' parametersJsonSchema is not a JSON object: ${abbreviate(redact(tool.parametersJsonSchema))}",
        )
    }

    private fun stopReason(raw: String): StopReason = when (raw) {
        "end_turn", "stop_sequence" -> StopReason.EndTurn
        "max_tokens" -> StopReason.MaxTokens
        "tool_use" -> StopReason.ToolUse
        "refusal" -> StopReason.ContentFilter
        else -> StopReason.Unknown(raw)
    }

    private companion object {
        const val API_VERSION = "2023-06-01"
    }
}
