package dev.pocketagent.llm.conformance

import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets.UTF_8

/** System property every consumer build must set to the absolute path of `<repo>/m0/llm`. */
internal const val LLM_ROOT_PROPERTY = "pocketagent.llm.root"

/**
 * Locates the oracle: `jvm/conformance/cases.json` plus the `fixtures/` directory.
 * Fixture paths inside cases.json are relative to `fixtures/`.
 */
internal class Oracle private constructor(val root: File) {
    val fixturesDir: File = File(root, "fixtures")
    val casesFile: File = File(root, "jvm/conformance/cases.json")

    fun fixture(relativePath: String): File {
        val file = File(fixturesDir, relativePath)
        require(file.canonicalPath.startsWith(fixturesDir.canonicalPath + File.separator)) {
            "fixture path escapes m0/llm/fixtures: $relativePath"
        }
        return file
    }

    companion object {
        fun locate(): Oracle {
            val configured = System.getProperty(LLM_ROOT_PROPERTY)
                ?: error(
                    "system property '$LLM_ROOT_PROPERTY' must point at <repo>/m0/llm; " +
                        "set it from Gradle (e.g. systemProperty(\"$LLM_ROOT_PROPERTY\", ...))",
                )
            val oracle = Oracle(File(configured))
            check(oracle.root.isDirectory) { "$LLM_ROOT_PROPERTY=$configured is not a directory" }
            check(oracle.casesFile.isFile) { "cases.json not found at ${oracle.casesFile}" }
            check(oracle.fixturesDir.isDirectory) { "fixtures dir not found at ${oracle.fixturesDir}" }
            return oracle
        }
    }
}

/** One scripted HTTP response from a case's `responses` array. */
internal class CaseResponse(
    val status: Int,
    val bodyBytes: ByteArray?,
    val bodyText: String?,
    val contentType: String,
    val headers: List<Pair<String, String>>,
    val behavior: Behavior?,
)

/** Simulated transport behaviour attached to a scripted response. */
internal sealed interface Behavior {
    /** Write the body in chunks of [bytes], flushing each chunk. */
    data class ChunkBytes(val bytes: Int) : Behavior
    /** Close the socket abruptly after the last body byte instead of a clean end. */
    data object DisconnectAtEof : Behavior
    data class DisconnectAfterBytes(val bytes: Int) : Behavior
    data class DelayHeadersMs(val millis: Long) : Behavior
    data class ThrottleBytesPer100ms(val bytesPer100ms: Int) : Behavior
}

internal class CaseSpec(
    val id: String,
    val server: String,
    val stream: Boolean,
    val timeoutMs: Long,
    val requestPreset: String,
    val cancelAfterMs: Long?,
    val interruptAwaitAfterMs: Long?,
    val cancelRaceIterations: Int?,
    val responses: List<CaseResponse>,
    val expect: Expect,
    /** Unknown top-level case keys; the runner fails the case if this is non-empty. */
    val unknownKeys: List<String>,
)

/** `expect` block. Absent fields (null) are not checked. */
internal class Expect(
    val turn: TurnExpect?,
    val error: String?,
    val httpCode: Int?,
    val bodyContains: String?,
    val attempts: Int?,
    val requestCount: Int?,
    val completedRequestCount: Int?,
    val otherServerRequestCount: Int?,
    val minElapsedMs: Long?,
    val maxElapsedMs: Long?,
    val maxMsAfterCancel: Long?,
    val authHeader: String?,
    val requestBodyShape: String?,
    /** Documentation only; never changes assertions. */
    val note: String?,
    /** Expected result for additional await() calls after cancellation. */
    val subsequentAwaits: String?,
    val workerThreadsReleased: Boolean?,
    /** Unknown `expect` keys; the runner fails the case if this is non-empty. */
    val unknownKeys: List<String>,
)

internal class TurnExpect(
    val hasText: Boolean,
    val text: String?,
    val reasoningNonEmpty: Boolean,
    val hasToolCalls: Boolean,
    val toolCalls: List<ToolCallExpect>?,
    val stop: String?,
    val hasUsage: Boolean,
    val usage: UsageExpect?,
    val attempts: Int?,
)

internal class ToolCallExpect(val id: String, val name: String, val argumentsJson: String)

internal class UsageExpect(
    val inputTokens: Int?,
    val outputTokens: Int?,
    val cachedInputTokens: Int?,
    val reasoningTokens: Int?,
)

private val CASE_KEYS = setOf(
    "id",
    "stream",
    "responses",
    "expect",
    "timeoutMs",
    "cancelAfterMs",
    "request",
    "server",
    "interruptAwaitAfterMs",
    "cancelRace",
)

private val EXPECT_KEYS = setOf(
    "turn",
    "error",
    "code",
    "bodyContains",
    "attempts",
    "requestCount",
    "completedRequestCount",
    "otherServerRequestCount",
    "minElapsedMs",
    "maxElapsedMs",
    "maxMsAfterCancel",
    "authHeader",
    "requestBody",
    "note",
    "subsequentAwaits",
    "workerThreadsReleased",
)

private fun JSONObject.unknownKeys(known: Set<String>): List<String> =
    keySet().filterNot { it in known }.sorted()

internal fun loadCases(oracle: Oracle): List<CaseSpec> {
    val document = try {
        JSONObject(oracle.casesFile.readText(UTF_8))
    } catch (e: JSONException) {
        error("cases.json is not valid JSON: ${e.message}")
    }
    val cases = document.optJSONArray("cases") ?: error("cases.json has no 'cases' array")
    val specs = (0 until cases.length()).map { index -> parseCase(cases.getJSONObject(index), oracle) }
    check(specs.isNotEmpty()) { "cases.json contains no cases" }
    return specs
}

private fun parseCase(json: JSONObject, oracle: Oracle): CaseSpec {
    val id = json.optString("id", "<unnamed>")
    try {
        val cancelRace = json.optJSONObject("cancelRace")?.let { race ->
            check(race.has("iterations")) { "cancelRace requires 'iterations'" }
            val iterations = race.getInt("iterations")
            check(iterations > 0) { "cancelRace.iterations must be positive" }
            iterations
        }
        return CaseSpec(
            id = id,
            server = json.stringOrNull("server") ?: "http",
            stream = json.getBoolean("stream"),
            timeoutMs = json.longOrNull("timeoutMs") ?: 10_000L,
            requestPreset = json.stringOrNull("request") ?: "REQ_SIMPLE",
            cancelAfterMs = json.longOrNull("cancelAfterMs"),
            interruptAwaitAfterMs = json.longOrNull("interruptAwaitAfterMs"),
            cancelRaceIterations = cancelRace,
            responses = (0 until json.getJSONArray("responses").length()).map { index ->
                parseResponse(json.getJSONArray("responses").getJSONObject(index), oracle)
            },
            expect = parseExpect(json.getJSONObject("expect")),
            unknownKeys = json.unknownKeys(CASE_KEYS),
        )
    } catch (e: RuntimeException) {
        throw IllegalStateException("case '$id': ${e.message}", e)
    }
}

private val behaviorPattern = Regex("^([a-z0-9_]+):(\\d+)$")

private fun parseResponse(json: JSONObject, oracle: Oracle): CaseResponse {
    val bodyPath = json.stringOrNull("body")
    val bodyText = json.stringOrNull("bodyText")
    check(bodyPath == null || bodyText == null) { "a response must not set both 'body' and 'bodyText'" }
    val headers = json.optJSONObject("headers")?.let { objectValue ->
        objectValue.keySet().map { name -> name to objectValue.getString(name) }
    } ?: emptyList()
    return CaseResponse(
        status = json.optInt("status", 200),
        // Binary fixtures (invalid UTF-8, oversized SSE lines) must stay raw bytes.
        bodyBytes = bodyPath?.let { oracle.fixture(it).readBytes() },
        bodyText = bodyText,
        contentType = json.stringOrNull("contentType") ?: defaultContentType(bodyPath),
        headers = headers,
        behavior = json.stringOrNull("behavior")?.let { parseBehavior(it) },
    )
}

private fun defaultContentType(bodyPath: String?): String = when {
    bodyPath == null -> "text/plain; charset=utf-8"
    bodyPath.endsWith(".sse") -> "text/event-stream"
    bodyPath.endsWith(".json") -> "application/json"
    else -> "text/plain; charset=utf-8"
}

private fun parseBehavior(raw: String): Behavior {
    if (raw == "disconnect_at_eof") return Behavior.DisconnectAtEof
    val match = behaviorPattern.matchEntire(raw) ?: error("unsupported response behavior '$raw'")
    val (name, amount) = match.destructured
    val number = amount.toLong()
    return when (name) {
        "chunk_bytes" -> {
            check(number in 1..Int.MAX_VALUE) { "chunk_bytes must be positive" }
            Behavior.ChunkBytes(number.toInt())
        }
        "disconnect_after_bytes" -> Behavior.DisconnectAfterBytes(number.toInt())
        "delay_headers_ms" -> Behavior.DelayHeadersMs(number)
        "throttle_bytes_per_100ms" -> Behavior.ThrottleBytesPer100ms(number.toInt())
        else -> error("unsupported response behavior '$raw'")
    }
}

private fun parseExpect(json: JSONObject): Expect = Expect(
    turn = json.optJSONObject("turn")?.let { parseTurnExpect(it) },
    error = json.stringOrNull("error"),
    httpCode = json.intOrNull("code"),
    bodyContains = json.stringOrNull("bodyContains"),
    attempts = json.intOrNull("attempts"),
    requestCount = json.intOrNull("requestCount"),
    completedRequestCount = json.intOrNull("completedRequestCount"),
    otherServerRequestCount = json.intOrNull("otherServerRequestCount"),
    minElapsedMs = json.longOrNull("minElapsedMs"),
    maxElapsedMs = json.longOrNull("maxElapsedMs"),
    maxMsAfterCancel = json.longOrNull("maxMsAfterCancel"),
    authHeader = json.stringOrNull("authHeader"),
    requestBodyShape = json.stringOrNull("requestBody"),
    note = json.stringOrNull("note"),
    subsequentAwaits = json.stringOrNull("subsequentAwaits"),
    workerThreadsReleased = if (json.has("workerThreadsReleased") && !json.isNull("workerThreadsReleased")) {
        json.getBoolean("workerThreadsReleased")
    } else {
        null
    },
    unknownKeys = json.unknownKeys(EXPECT_KEYS),
)

private fun parseTurnExpect(json: JSONObject): TurnExpect = TurnExpect(
    hasText = json.has("text"),
    text = json.stringOrNull("text"),
    reasoningNonEmpty = json.optBoolean("reasoningNonEmpty", false),
    hasToolCalls = json.has("toolCalls"),
    toolCalls = json.optJSONArray("toolCalls")?.let { calls ->
        (0 until calls.length()).map { index ->
            val call = calls.getJSONObject(index)
            ToolCallExpect(call.getString("id"), call.getString("name"), call.getString("argumentsJson"))
        }
    },
    stop = json.stringOrNull("stop"),
    hasUsage = json.has("usage"),
    usage = json.optJSONObject("usage")?.let { parseUsageExpect(it) },
    attempts = json.intOrNull("attempts"),
)

private fun parseUsageExpect(json: JSONObject): UsageExpect = UsageExpect(
    inputTokens = json.intOrNull("inputTokens"),
    outputTokens = json.intOrNull("outputTokens"),
    cachedInputTokens = json.intOrNull("cachedInputTokens"),
    reasoningTokens = json.intOrNull("reasoningTokens"),
)

internal fun JSONObject.stringOrNull(key: String): String? =
    if (has(key) && !isNull(key)) getString(key) else null

internal fun JSONObject.intOrNull(key: String): Int? =
    if (has(key) && !isNull(key)) getInt(key) else null

internal fun JSONObject.longOrNull(key: String): Long? =
    if (has(key) && !isNull(key)) getLong(key) else null

internal fun abbreviate(text: String, max: Int = 200): String =
    if (text.length <= max) text else text.take(max) + "\u2026"
