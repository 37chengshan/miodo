package dev.pocketagent.llm.gemini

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
import dev.pocketagent.llm.http.booleanOrNull
import dev.pocketagent.llm.http.arrayOrNull
import dev.pocketagent.llm.http.at
import dev.pocketagent.llm.http.intOrNull
import dev.pocketagent.llm.http.objectOrNull
import dev.pocketagent.llm.http.redactSecret
import dev.pocketagent.llm.http.rejectErrorObject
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
 * Google Gemini adapter: `POST {base}/v1beta/models/{model}:generateContent`, `x-goog-api-key`.
 * The request maps the contract's messages to `contents` + `systemInstruction` +
 * `generationConfig.maxOutputTokens`; the reply maps to the same [Turn], [StopReason] and
 * [LlmError] the OpenAI adapter produces, over the shared [WireClient] transport.
 *
 * Non-stream only: the planner needs one plain-text reply.
 */
class GeminiChatClient(
    baseUrl: String,
    apiKey: String,
    maxTokens: Int = GEMINI_DEFAULT_MAX_TOKENS,
    http: OkHttpClient = DEFAULT_WIRE_CLIENT,
    thinkingDepth: dev.pocketagent.model.ThinkingDepth? = null,
    /**
     * The owner's thinking level for this model ([dev.pocketagent.model.ReasoningCatalog.wire] form), or null to let
     * the family table below choose (Mika's documented behaviour, and what every build before M5 did).
     *
     * A value here wins over [thinkingDepth]: it is the chip the settings page shows selected.
     */
    reasoningLevel: String? = null,
) : ChatClient {

    private val inner = WireClient(baseUrl, GeminiProtocol(apiKey, maxTokens, thinkingDepth, reasoningLevel), http)

    override fun start(request: ChatRequest): PendingTurn = inner.start(request)
}

const val GEMINI_DEFAULT_MAX_TOKENS = 1024

/**
 * The model id as one URL data segment, or null when it could change the path.
 *
 * Gemini's adapter is the only one that puts a model name into a URL. A picker entry or a typed id must not be
 * able to add `/`, `..`, a query/fragment, an encoded separator (`%2f`, `%2e`) or a backslash; the legitimate
 * `models/` resource prefix is stripped once. Ordinary family ids (`gemini-2.5-flash`) are unaffected.
 */
internal fun validGeminiModelId(raw: String): String? {
    val id = raw.trim().removePrefix("models/")
    if (id.isEmpty() || id == "." || id == "..") return null
    if (id.any { it == '/' || it == '\\' || it == '?' || it == '#' || it.isWhitespace() || it.isISOControl() }) {
        return null
    }
    if (".." in id) return null
    // Percent-encoded path separators and dot segments must be refused before OkHttp can decode them.
    val lower = id.lowercase()
    if (lower.contains("%2f") || lower.contains("%2e") || lower.contains("%5c")) return null
    return id
}

internal class GeminiProtocol(
    private val apiKey: String,
    private val maxTokens: Int = GEMINI_DEFAULT_MAX_TOKENS,
    private val thinkingDepth: dev.pocketagent.model.ThinkingDepth? = null,
    /** The explicit level the owner picked, which wins over [thinkingDepth] when set. */
    private val reasoningLevel: String? = null,
) : WireProtocol {

    init {
        require(maxTokens > 0) { "maxTokens must be positive" }
    }

    override fun endpointPath(model: String): String {
        val id = validGeminiModelId(model)
            ?: throw LlmError.Malformed("invalid Gemini model id")
        return "v1beta/models/$id:generateContent"
    }

    override fun redact(text: String): String = redactSecret(text, apiKey)

    override fun applyHeaders(builder: Request.Builder) {
        if (apiKey.isNotBlank()) builder.header("x-goog-api-key", apiKey)
    }

    override fun encode(request: ChatRequest): String {
        val body = JSONObject()
        val system = request.messages.filterIsInstance<Message.System>().joinToString("\n\n") { it.text }
        if (system.isNotEmpty()) body.put("systemInstruction", JSONObject().put("parts", JSONArray().put(text(system))))
        body.put("contents", encodeContents(request.messages))
        body.put("generationConfig", generationConfig(request.model))
        if (request.tools.isNotEmpty()) body.put("tools", encodeTools(request.tools))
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
        val candidates = arrayOrNull(root, "candidates", "response")
        if (candidates == null || candidates.length() == 0) throw LlmError.Empty()
        val candidate = candidates.opt(0) as? JSONObject
            ?: throw LlmError.Malformed("response.candidates[0] is not an object")
        val parts = objectOrNull(candidate, "content", "response.candidates[0]")
            ?.let { arrayOrNull(it, "parts", "response.candidates[0].content") }

        val text = StringBuilder()
        var textSeen = false
        val reasoning = StringBuilder()
        var reasoningSeen = false
        val toolCalls = ArrayList<ToolCall>()
        if (parts != null) {
            for (index in 0 until parts.length()) {
                val path = at("response.candidates[0].content.parts", index)
                val part = parts.opt(index) as? JSONObject
                    ?: throw LlmError.Malformed("$path is not an object")
                // Validated for every part, not only text parts: a functionCall with a non-boolean
                // thought field is still a protocol violation.
                val thought = booleanOrNull(part, "thought", path) == true
                val piece = stringOrNull(part, "text", path)
                if (!piece.isNullOrEmpty()) {
                    if (thought) {
                        reasoning.append(piece)
                        reasoningSeen = true
                    } else {
                        text.append(piece)
                        textSeen = true
                    }
                }
                val call = objectOrNull(part, "functionCall", path)
                if (call != null) {
                    val name = stringOrNull(call, "name", "$path.functionCall")?.takeIf { it.isNotEmpty() }
                        ?: throw LlmError.Malformed("$path.functionCall has no name")
                    // No args means "no parameters"; the Turn contract wants a JSON object either way.
                    val args = (objectOrNull(call, "args", "$path.functionCall") ?: JSONObject()).toString()
                    val id = "gemini-call-$index"
                    requireToolArguments(id, args, ::redact)
                    // Gemini sends no call id; ids are only ever echoed back to the model we generate them for.
                    toolCalls.add(ToolCall(id, name, args))
                }
            }
        }

        if (!textSeen && !reasoningSeen && toolCalls.isEmpty()) throw LlmError.Empty()
        val raw = stringOrNull(candidate, "finishReason", "response.candidates[0]")
        val stop = when {
            raw.isNullOrEmpty() -> StopReason.Unknown("")
            // Gemini reports STOP even when the reply is a function call; the Turn contract says a
            // reply carrying tool calls is ToolUse, so the caller does not treat it as a final answer.
            raw == "STOP" && toolCalls.isNotEmpty() -> StopReason.ToolUse
            else -> stopReason(raw)
        }
        val usage = objectOrNull(root, "usageMetadata", "response")?.let {
            Usage(
                inputTokens = intOrNull(it, "promptTokenCount", "usageMetadata") ?: 0,
                outputTokens = intOrNull(it, "candidatesTokenCount", "usageMetadata") ?: 0,
                cachedInputTokens = intOrNull(it, "cachedContentTokenCount", "usageMetadata") ?: 0,
                reasoningTokens = intOrNull(it, "thoughtsTokenCount", "usageMetadata") ?: 0,
            )
        }
        return Turn(
            text = if (textSeen) text.toString() else null,
            reasoning = if (reasoningSeen) reasoning.toString() else null,
            toolCalls = toolCalls,
            stop = stop,
            usage = usage,
            attempts = attempts,
        )
    }

    /**
     * Gemini 2.5 spends output tokens on thinking before answering; with `maxOutputTokens` at the
     * planner's 1024 that can come back as an Empty reply, so a planning request sets a budget:
     * Flash/Flash-Lite can switch thinking off (0), Pro cannot and rejects 0, so it gets the
     * documented minimum (128). Models without a per-request budget (2.0, 3.x) get no field at all.
     */
    private fun generationConfig(model: String): JSONObject {
        val config = JSONObject().put("maxOutputTokens", maxTokens)
        thinkingConfig(model)?.let { thinking -> config.put("thinkingConfig", thinking) }
        return config
    }

    /**
     * The `thinkingConfig` this request carries, or null to omit the field.
     *
     * Two generations spell it two ways (Mika, GeminiModel.kt:91-100): 2.5 takes a numeric `thinkingBudget`, 3.x takes
     * a named `thinkingLevel` (and `thinkingBudget: 0` for off). An explicit owner choice is honoured on both; the
     * three-way shortcut only ever applied to 2.5, and that stays true so no build's existing requests move.
     */
    private fun thinkingConfig(model: String): JSONObject? {
        val id = model.removePrefix("models/").lowercase()
        val explicit = dev.pocketagent.model.ReasoningWire.geminiBudget(reasoningLevel)
        if (id.startsWith("gemini-3")) {
            if (explicit == null) return null
            return if (explicit == 0) {
                JSONObject().put("thinkingBudget", 0)
            } else {
                JSONObject().put("includeThoughts", true).put("thinkingLevel", levelName(reasoningLevel, explicit))
            }
        }
        val budget = thinkingBudget(model) ?: return null
        return JSONObject().put("thinkingBudget", budget)
    }

    /** A 3.x level name from the owner's choice; a numeric budget is ranked onto the documented five steps. */
    private fun levelName(wire: String?, budget: Int): String {
        val clean = wire?.trim()?.lowercase().orEmpty()
        if (clean in LEVEL_NAMES) return clean.uppercase()
        return when {
            budget <= 1_024 -> "LOW"
            budget <= 8_192 -> "MEDIUM"
            else -> "HIGH"
        }
    }

    private fun thinkingBudget(model: String): Int? {
        val id = model.removePrefix("models/").lowercase()
        if (!id.startsWith("gemini-2.5")) return null
        val minimum = when {
            id.contains("flash") -> 0
            id.contains("pro") -> THINKING_MIN_FOR_PRO
            else -> return null
        }
        // M5: an explicit choice the owner made is what the request carries; the three-way shortcut below is only
        // the default for a model nobody picked a level for.
        val explicit = dev.pocketagent.model.ReasoningWire.geminiBudget(reasoningLevel)
        if (explicit != null) return maxOf(minimum, explicit.coerceAtMost(MAX_THINKING_BUDGET))
        val extra = when (thinkingDepth) {
            dev.pocketagent.model.ThinkingDepth.Standard -> minOf(512, maxTokens / 4)
            dev.pocketagent.model.ThinkingDepth.Deep -> minOf(1536, maxTokens / 2)
            else -> 0
        }
        return minimum + extra
    }

    private fun encodeContents(messages: List<Message>): JSONArray {
        val out = JSONArray()
        val callNames = HashMap<String, String>()
        for (message in messages) {
            val role: String
            val parts: JSONArray
            when (message) {
                is Message.System -> continue

                is Message.User -> {
                    role = "user"
                    parts = JSONArray()
                    for (part in message.parts) {
                        parts.put(
                            when (part) {
                                is Part.Text -> text(part.text)
                                is Part.Image -> JSONObject().put(
                                    "inline_data",
                                    JSONObject()
                                        .put("mime_type", part.mime)
                                        .put("data", Base64.getEncoder().encodeToString(part.bytes)),
                                )
                            },
                        )
                    }
                }

                is Message.Assistant -> {
                    role = "model"
                    parts = JSONArray()
                    if (!message.text.isNullOrEmpty()) parts.put(text(message.text))
                    for (call in message.toolCalls) {
                        StrictJson.requireObject(call.argumentsJson, "tool call ${call.id} arguments", ::redact)
                        callNames[call.id] = call.name
                        parts.put(
                            JSONObject().put(
                                "functionCall",
                                JSONObject().put("name", call.name).put("args", JSONObject(call.argumentsJson)),
                            ),
                        )
                    }
                }

                is Message.ToolResult -> {
                    role = "user"
                    val name = callNames[message.toolCallId]
                        ?: throw LlmError.Malformed(
                            "tool result for '${message.toolCallId}' has no matching tool call in this request",
                        )
                    parts = JSONArray().put(
                        JSONObject().put(
                            "functionResponse",
                            JSONObject()
                                .put("name", name)
                                .put("response", JSONObject().put("content", message.content)),
                        ),
                    )
                }
            }
            if (parts.length() == 0) continue
            val last = if (out.length() == 0) null else out.opt(out.length() - 1) as? JSONObject
            if (last != null && last.optString("role") == role) {
                val lastParts = last.getJSONArray("parts")
                for (i in 0 until parts.length()) lastParts.put(parts.get(i))
            } else {
                out.put(JSONObject().put("role", role).put("parts", parts))
            }
        }
        return out
    }

    private fun encodeTools(tools: List<ToolSpec>): JSONArray = JSONArray().put(
        JSONObject().put("functionDeclarations", JSONArray().apply {
            for (tool in tools) {
                put(
                    JSONObject()
                        .put("name", tool.name)
                        .put("description", tool.description)
                        .put("parameters", schema(tool)),
                )
            }
        }),
    )

    private fun schema(tool: ToolSpec): JSONObject = try {
        JSONObject(tool.parametersJsonSchema)
    } catch (e: JSONException) {
        throw LlmError.Malformed(
            "tool '${tool.name}' parametersJsonSchema is not a JSON object: ${abbreviate(redact(tool.parametersJsonSchema))}",
        )
    }

    private fun text(value: String) = JSONObject().put("text", value)

    private fun stopReason(raw: String): StopReason = when (raw) {
        "STOP" -> StopReason.EndTurn
        "MAX_TOKENS" -> StopReason.MaxTokens
        "SAFETY", "RECITATION", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII" -> StopReason.ContentFilter
        else -> StopReason.Unknown(raw)
    }

    private companion object {
        /** Gemini 2.5 Pro cannot disable thinking; 128 is the documented minimum budget. */
        const val THINKING_MIN_FOR_PRO = 128

        /** The documented ceiling for one request's thinking budget on 2.5 models. */
        const val MAX_THINKING_BUDGET = 24_576

        /** The named levels 3.x documents for `thinkingLevel`. */
        val LEVEL_NAMES = setOf("minimal", "low", "medium", "high", "max")
    }
}
