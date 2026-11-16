package dev.pocketagent.apksize

import android.content.res.AssetManager
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.StopReason
import dev.pocketagent.llm.ToolCall
import dev.pocketagent.llm.ToolSpec
import dev.pocketagent.llm.Turn
import dev.pocketagent.llm.okhttp.OkHttpChatClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.math.BigDecimal
import java.net.InetAddress
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Replays, inside this release APK, the oracle cases that exercise JSON parsing and tool calls.
 *
 * The client under test is the real R8-minified [OkHttpChatClient]. cases.json and the fixtures are
 * packaged read-only as assets; responses are served by an in-process [MockWebServer] on 127.0.0.1
 * (cleartext is allowed for that host by the app's network-security-config).
 */
object ReplayRunner {

    /** The subset requested for T4b: JSON parsing + tool calls. */
    private val CASE_IDS = listOf(
        "rec-nonstream-toolcall",
        "rec-stream-toolcall",
        "rec-stream-text-after-toolresult",
        "multi-toolcall",
        "bad-args",
        "v3-tool-id-changes",
        "v3-duplicate-tool-id",
        "v3-negative-index",
        "v3-missing-index",
        "v3-wrong-type-content",
        "v3-object-arguments",
        "v3-trailing-garbage-args",
        "v3-duplicate-key-args",
        "v3-lenient-json-args",
        "v3-oversized-args",
        "v3-invalid-utf8",
        "v3-utf8-split-bytes",
        "v4-nonstream-trailing-garbage",
        "v4-nonstream-duplicate-key",
        "v4-nonstream-single-quoted",
        "v4-sse-event-trailing-garbage",
        "v4-sse-event-duplicate-key",
    )

    private const val API_KEY = "test-key"
    private const val DEFAULT_TIMEOUT_MS = 10_000L

    private val TAP = ToolSpec(
        "tap",
        "Tap one element of the current screen by its ref number.",
        """{"type":"object","properties":{"ref":{"type":"integer"},"why":{"type":"string"}},"required":["ref"]}""",
    )

    fun run(assets: AssetManager, log: (String) -> Unit) {
        val oracle = JSONObject(readText(assets, "cases.json"))
        val all = oracle.getJSONArray("cases")
        val byId = HashMap<String, JSONObject>(all.length())
        for (index in 0 until all.length()) {
            val case = all.getJSONObject(index)
            byId[case.getString("id")] = case
        }
        log("REPLAY cases=${CASE_IDS.size} client=OkHttpChatClient")
        var passed = 0
        var failed = 0
        for (id in CASE_IDS) {
            val spec = byId[id]
            if (spec == null) {
                failed++
                log("CASE $id FAIL missing from cases.json")
                continue
            }
            val failure = try {
                runCase(assets, spec)
            } catch (t: Throwable) {
                "harness crash ${t.javaClass.name}: ${t.message}"
            }
            if (failure == null) {
                passed++
                log("CASE $id PASS")
            } else {
                failed++
                log("CASE $id FAIL $failure")
            }
        }
        log("REPLAY passed=$passed failed=$failed total=${CASE_IDS.size}")
    }

    private fun runCase(assets: AssetManager, spec: JSONObject): String? {
        val stream = spec.getBoolean("stream")
        val timeoutMs = spec.optLong("timeoutMs", DEFAULT_TIMEOUT_MS)
        val preset = spec.optString("request", "REQ_SIMPLE")
        val request = buildRequest(assets, preset, stream, timeoutMs)
        val responses = parseResponses(assets, spec.getJSONArray("responses"))

        val server = MockWebServer()
        server.dispatcher = ScriptedBackend(responses)
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            val client = OkHttpChatClient("http://127.0.0.1:${server.port}/v1/", API_KEY)
            val pending = try {
                client.start(request)
            } catch (t: Throwable) {
                return "start() threw ${t.javaClass.name}: ${t.message}"
            }
            var turn: Turn? = null
            var error: LlmError? = null
            var unexpected: Throwable? = null
            try {
                turn = pending.await()
            } catch (e: LlmError) {
                error = e
            } catch (t: Throwable) {
                unexpected = t
            }
            val recorded = drain(server)
            val requestCount = server.requestCount
            return verify(assets, spec, turn, error, unexpected, recorded, requestCount)
        } finally {
            server.shutdown()
        }
    }

    private fun buildRequest(assets: AssetManager, preset: String, stream: Boolean, timeoutMs: Long): ChatRequest =
        when (preset) {
            "REQ_SIMPLE" -> ChatRequest(
                model = "m",
                messages = listOf(Message.System("sys"), Message.User(listOf(Part.Text("hi")))),
                tools = listOf(TAP),
                stream = stream,
                timeoutMs = timeoutMs,
            )

            "REQ_TWO_TURN" -> twoTurn(assets, stream, timeoutMs)

            "REQ_IMAGE" -> ChatRequest(
                model = "m",
                messages = listOf(
                    Message.System("sys"),
                    Message.User(listOf(Part.Text("look"), Part.Image(ByteArray(64) { it.toByte() }, "image/jpeg"))),
                ),
                tools = listOf(TAP),
                stream = stream,
                timeoutMs = timeoutMs,
            )

            else -> error("unsupported request preset '$preset'")
        }

    private fun twoTurn(assets: AssetManager, stream: Boolean, timeoutMs: Long): ChatRequest {
        val document = JSONObject(readText(assets, "recorded/t2-stream-after-toolresult.request.json"))
        val messages = document.getJSONArray("messages")
        val mappedMessages = (0 until messages.length()).map { index ->
            val message = messages.getJSONObject(index)
            when (val role = message.getString("role")) {
                "system" -> Message.System(message.getString("content"))
                "user" -> Message.User(listOf(Part.Text(message.getString("content"))))
                "assistant" -> Message.Assistant(
                    text = if (message.has("content") && !message.isNull("content")) {
                        message.getString("content")
                    } else {
                        null
                    },
                    toolCalls = message.optJSONArray("tool_calls")?.let { calls ->
                        (0 until calls.length()).map { callIndex ->
                            val call = calls.getJSONObject(callIndex)
                            val function = call.getJSONObject("function")
                            ToolCall(call.getString("id"), function.getString("name"), function.getString("arguments"))
                        }
                    } ?: emptyList(),
                )
                "tool" -> Message.ToolResult(message.getString("tool_call_id"), message.getString("content"))
                else -> error("unsupported fixture role '$role'")
            }
        }
        val tools = document.getJSONArray("tools")
        val mappedTools = (0 until tools.length()).map { index ->
            val function = tools.getJSONObject(index).getJSONObject("function")
            ToolSpec(function.getString("name"), function.getString("description"), function.getJSONObject("parameters").toString())
        }
        return ChatRequest(document.getString("model"), mappedMessages, mappedTools, stream, timeoutMs)
    }

    private class ScriptedResponse(
        val status: Int,
        val bodyBytes: ByteArray?,
        val bodyText: String?,
        val contentType: String,
        val headers: List<Pair<String, String>>,
        val behavior: String?,
    )

    private fun parseResponses(assets: AssetManager, array: JSONArray): List<ScriptedResponse> =
        (0 until array.length()).map { index ->
            val response = array.getJSONObject(index)
            val bodyPath = response.stringOrNull("body")
            val bodyText = response.stringOrNull("bodyText")
            require(bodyPath == null || bodyText == null) { "response must not set both body and bodyText" }
            val headers = response.optJSONObject("headers")?.let { headerObject ->
                keysOf(headerObject).map { name -> name to headerObject.getString(name) }
            } ?: emptyList()
            ScriptedResponse(
                status = response.optInt("status", 200),
                bodyBytes = bodyPath?.let { readBytes(assets, it) },
                bodyText = bodyText,
                contentType = response.stringOrNull("contentType") ?: when {
                    bodyPath == null -> "text/plain; charset=utf-8"
                    bodyPath.endsWith(".sse") -> "text/event-stream"
                    bodyPath.endsWith(".json") -> "application/json"
                    else -> "text/plain; charset=utf-8"
                },
                headers = headers,
                behavior = response.stringOrNull("behavior"),
            )
        }

    private class ScriptedBackend(private val responses: List<ScriptedResponse>) : Dispatcher() {
        private val next = AtomicInteger()

        override fun dispatch(request: RecordedRequest): MockResponse {
            val index = next.getAndIncrement()
            val scripted = responses.getOrNull(index)
                ?: return MockResponse()
                    .setResponseCode(500)
                    .setBody("replay: unexpected request #${index + 1}; responses exhausted")
            val bytes = scripted.bodyBytes ?: scripted.bodyText?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
            val response = MockResponse().setResponseCode(scripted.status)
            response.setHeader("Content-Type", scripted.contentType)
            for ((name, value) in scripted.headers) {
                response.setHeader(name, value)
            }
            response.setBody(Buffer().write(bytes))
            val behavior = scripted.behavior
            if (behavior != null) {
                val match = Regex("^chunk_bytes:(\\d+)$").matchEntire(behavior)
                if (match != null) {
                    // Same technique as the shared runner: flush `bytes` per 1 ms period.
                    response.throttleBody(match.groupValues[1].toLong(), 1, TimeUnit.MILLISECONDS)
                } else {
                    return MockResponse().setResponseCode(500).setBody("replay: unsupported behavior '$behavior'")
                }
            }
            return response
        }
    }

    private fun drain(server: MockWebServer): List<RecordedRequest> {
        val requests = ArrayList<RecordedRequest>()
        while (true) {
            val request = server.takeRequest(1, TimeUnit.MILLISECONDS) ?: break
            requests.add(request)
        }
        return requests
    }

    private fun verify(
        assets: AssetManager,
        spec: JSONObject,
        turn: Turn?,
        error: LlmError?,
        unexpected: Throwable?,
        recorded: List<RecordedRequest>,
        requestCount: Int,
    ): String? {
        val expect = spec.getJSONObject("expect")
        val handled = setOf("turn", "error", "code", "bodyContains", "attempts", "requestCount", "requestBody")
        for (key in keysOf(expect)) {
            if (key !in handled) return "unsupported expectation '$key'"
        }

        if (unexpected != null) {
            return "await() threw ${unexpected.javaClass.name}: ${unexpected.message}"
        }

        if (expect.has("error")) {
            val expectedName = expect.getString("error")
            val actual = error ?: return "expected $expectedName but the call returned a turn"
            val actualName = errorName(actual)
            if (expectedName != actualName) {
                return "expected $expectedName got $actualName (${actual.message})"
            }
            if (actual is LlmError.Http) {
                if (expect.has("code") && actual.code != expect.getInt("code")) {
                    return "Http.code ${actual.code} != ${expect.getInt("code")}"
                }
                if (expect.has("bodyContains") && !actual.body.contains(expect.getString("bodyContains"))) {
                    return "Http.body does not contain '${expect.getString("bodyContains")}'"
                }
                if (expect.has("attempts") && actual.attempts != expect.getInt("attempts")) {
                    return "Http.attempts ${actual.attempts} != ${expect.getInt("attempts")}"
                }
            } else if (expect.has("attempts") && requestCount != expect.getInt("attempts")) {
                return "attempts (observed as requestCount) $requestCount != ${expect.getInt("attempts")}"
            }
        } else {
            if (error != null) return "expected a turn but got ${errorName(error)}: ${error.message}"
            val actualTurn = turn ?: return "the call produced neither a turn nor an error"
            expect.optJSONObject("turn")?.let { expectedTurn ->
                verifyTurn(expectedTurn, actualTurn)?.let { return it }
            }
        }

        if (expect.has("requestCount") && requestCount != expect.getInt("requestCount")) {
            return "requestCount $requestCount != ${expect.getInt("requestCount")}"
        }

        if (expect.has("requestBody")) {
            val shape = expect.getString("requestBody")
            if (shape != "REQ_TWO_TURN_SHAPE") return "unsupported requestBody shape '$shape'"
            val body = recorded.firstOrNull()?.body?.clone()?.readUtf8() ?: return "no request was recorded"
            verifyTwoTurnShape(assets, body)?.let { return it }
        }
        return null
    }

    private fun verifyTurn(expect: JSONObject, turn: Turn): String? {
        if (expect.has("text")) {
            val expected = if (expect.isNull("text")) null else expect.getString("text")
            if (turn.text != expected) return "text '${turn.text}' != '${expected}'"
        }
        if (expect.optBoolean("reasoningNonEmpty", false) && turn.reasoning.isNullOrEmpty()) {
            return "reasoning is empty"
        }
        if (expect.has("toolCalls")) {
            val expectedCalls = expect.getJSONArray("toolCalls")
            if (expectedCalls.length() != turn.toolCalls.size) {
                return "toolCalls size ${turn.toolCalls.size} != ${expectedCalls.length()}"
            }
            for (index in 0 until expectedCalls.length()) {
                val expected = expectedCalls.getJSONObject(index)
                val actual = turn.toolCalls[index]
                if (expected.getString("id") != actual.id) return "toolCalls[$index].id '${actual.id}'"
                if (expected.getString("name") != actual.name) return "toolCalls[$index].name '${actual.name}'"
                val expectedArguments = expected.getString("argumentsJson")
                if (!jsonEquals(expectedArguments, actual.argumentsJson)) {
                    return "toolCalls[$index].arguments '${actual.argumentsJson}' != '$expectedArguments'"
                }
            }
        }
        if (expect.has("stop")) {
            val expected = expect.getString("stop")
            val actual = stopName(turn.stop)
            if (actual != expected) return "stop $actual != $expected"
        }
        if (expect.has("usage")) {
            if (expect.isNull("usage")) {
                if (turn.usage != null) return "usage ${turn.usage} != null"
            } else {
                val expected = expect.getJSONObject("usage")
                val actual = turn.usage ?: return "usage is null"
                if (expected.has("inputTokens") && expected.getInt("inputTokens") != actual.inputTokens) {
                    return "usage.inputTokens ${actual.inputTokens}"
                }
                if (expected.has("outputTokens") && expected.getInt("outputTokens") != actual.outputTokens) {
                    return "usage.outputTokens ${actual.outputTokens}"
                }
                if (expected.has("cachedInputTokens") && expected.getInt("cachedInputTokens") != actual.cachedInputTokens) {
                    return "usage.cachedInputTokens ${actual.cachedInputTokens}"
                }
                if (expected.has("reasoningTokens") && expected.getInt("reasoningTokens") != actual.reasoningTokens) {
                    return "usage.reasoningTokens ${actual.reasoningTokens}"
                }
            }
        }
        if (expect.has("attempts") && expect.getInt("attempts") != turn.attempts) {
            return "turn.attempts ${turn.attempts} != ${expect.getInt("attempts")}"
        }
        return null
    }

    private fun verifyTwoTurnShape(assets: AssetManager, body: String): String? {
        val expected = JSONObject(readText(assets, "recorded/t2-stream-after-toolresult.request.json"))
        val actual = try {
            JSONObject(body)
        } catch (e: JSONException) {
            return "request body is not JSON: ${body.take(160)}"
        }
        reconcileAllowedDifferences(expected, actual)
        return difference(expected, actual, "$")
    }

    private fun reconcileAllowedDifferences(expected: JSONObject, actual: JSONObject) {
        val expectedMessages = expected.optJSONArray("messages")
        val actualMessages = actual.optJSONArray("messages")
        if (expectedMessages != null && actualMessages != null) {
            for (index in 0 until minOf(expectedMessages.length(), actualMessages.length())) {
                val expectedMessage = expectedMessages.optJSONObject(index) ?: continue
                val actualMessage = actualMessages.optJSONObject(index) ?: continue
                if (expectedMessage.optString("role") == "assistant" && actualMessage.optString("role") == "assistant") {
                    if (!actualMessage.has("reasoning")) expectedMessage.remove("reasoning")
                    if (!actualMessage.has("content")) actualMessage.put("content", JSONObject.NULL)
                }
            }
        }
        if (expected.opt("tool_choice") == "auto" && !actual.has("tool_choice")) {
            actual.put("tool_choice", "auto")
        }
    }

    // ---- semantic JSON comparison -----------------------------------------------------------

    private fun jsonEquals(expectedJson: String, actualJson: String): Boolean {
        val expected = try {
            JSONTokener(expectedJson).nextValue()
        } catch (e: JSONException) {
            return false
        }
        val actual = try {
            JSONTokener(actualJson).nextValue()
        } catch (e: JSONException) {
            return false
        }
        return sameJson(expected, actual)
    }

    private fun sameJson(expected: Any?, actual: Any?): Boolean {
        val left = unwrap(expected)
        val right = unwrap(actual)
        return when {
            left == null || right == null -> left == null && right == null
            left is JSONObject && right is JSONObject -> {
                val keys = keysOf(left)
                keys == keysOf(right) && keys.all { sameJson(left.opt(it), right.opt(it)) }
            }
            left is JSONArray && right is JSONArray ->
                left.length() == right.length() && (0 until left.length()).all { sameJson(left.opt(it), right.opt(it)) }
            left is Number && right is Number ->
                BigDecimal(left.toString()).compareTo(BigDecimal(right.toString())) == 0
            else -> left == right
        }
    }

    private fun difference(expected: Any?, actual: Any?, path: String): String? {
        val left = unwrap(expected)
        val right = unwrap(actual)
        if (left == null || right == null) {
            return if (left == null && right == null) null
            else "$path: expected ${render(left)}, was ${render(right)}"
        }
        if (left is JSONObject && right is JSONObject) {
            val leftKeys = keysOf(left)
            val rightKeys = keysOf(right)
            val missing = leftKeys - rightKeys
            if (missing.isNotEmpty()) return "$path: missing keys $missing"
            val extra = rightKeys - leftKeys
            if (extra.isNotEmpty()) return "$path: unexpected keys $extra"
            for (key in leftKeys) {
                difference(left.opt(key), right.opt(key), "$path.$key")?.let { return it }
            }
            return null
        }
        if (left is JSONArray && right is JSONArray) {
            if (left.length() != right.length()) return "$path: expected ${left.length()} elements, was ${right.length()}"
            for (index in 0 until left.length()) {
                difference(left.opt(index), right.opt(index), "$path[$index]")?.let { return it }
            }
            return null
        }
        if (left is Number && right is Number) {
            return if (BigDecimal(left.toString()).compareTo(BigDecimal(right.toString())) == 0) null
            else "$path: expected $left, was $right"
        }
        return if (left == right) null else "$path: expected ${render(left)}, was ${render(right)}"
    }

    private fun unwrap(value: Any?): Any? = if (value === JSONObject.NULL) null else value

    /** Android's org.json has no keySet(); keys() is available on both Android and the JVM. */
    private fun keysOf(value: JSONObject): Set<String> {
        val result = LinkedHashSet<String>()
        val iterator = value.keys()
        while (iterator.hasNext()) {
            result.add(iterator.next())
        }
        return result
    }

    private fun render(value: Any?): String = when (value) {
        null -> "null"
        is String -> "'${value.take(120)}'"
        else -> value.toString().take(120)
    }

    // ---- stable names under R8 --------------------------------------------------------------

    private fun errorName(error: LlmError): String = when (error) {
        is LlmError.Http -> "Http"
        is LlmError.Malformed -> "Malformed"
        is LlmError.Truncated -> "Truncated"
        is LlmError.Empty -> "Empty"
        is LlmError.Timeout -> "Timeout"
        is LlmError.Tls -> "Tls"
        is LlmError.Cancelled -> "Cancelled"
    }

    private fun stopName(stop: StopReason): String = when (stop) {
        StopReason.ToolUse -> "ToolUse"
        StopReason.EndTurn -> "EndTurn"
        StopReason.MaxTokens -> "MaxTokens"
        StopReason.ContentFilter -> "ContentFilter"
        is StopReason.Unknown -> "Unknown:${stop.raw}"
    }

    // ---- assets ----------------------------------------------------------------------------

    private fun readText(assets: AssetManager, path: String): String =
        assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }

    private fun readBytes(assets: AssetManager, path: String): ByteArray =
        assets.open(path).use { it.readBytes() }

    private fun JSONObject.stringOrNull(key: String): String? =
        if (has(key) && !isNull(key)) getString(key) else null
}
