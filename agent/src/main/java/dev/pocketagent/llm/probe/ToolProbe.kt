/*
 * Ported from wangzan101/Mika, app/src/main/java/com/wangzan101/mika/settings/ProviderStore.kt `probe(...)` plus
 * PROBE_TOOL / PROBE_SYSTEM / PROBE_TEXT (:1016, :1652-1656), Apache-2.0, commit
 * 6408516c6639e474fbd9953be4c4bf7f0e21b763. See NOTICE.
 *
 * What was taken: the whole idea — a connectivity check that *proves the model calls tools* by sending one no-argument
 * tool and asking it to call that tool, and the three-way answer (tool called / answered in prose / failed).
 * What was rewritten: the result type carries latency and the failure classification this app already has
 * ([TestResult], ModelProbe.kt:34-53), the tool is a sandbox echo so the call's arguments can be asserted rather than
 * eyeballed, and the probe reuses this app's own request spec per flavour instead of Mika's model factory.
 */
package dev.pocketagent.llm.probe

import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.ProviderClients
import dev.pocketagent.llm.ToolCall
import dev.pocketagent.llm.ToolSpec
import dev.pocketagent.llm.Turn
import dev.pocketagent.model.ApiFlavor
import dev.pocketagent.model.ModelSettings
import dev.pocketagent.model.Providers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import org.json.JSONObject
import java.io.InterruptedIOException

/**
 * Whether a settings form's provider + address + model + key can **call a tool**, which is what a task needs.
 *
 * The plain probe ([ModelProbe.testConnection]) only proves the endpoint answers. A model behind a gateway can answer
 * "pong" perfectly and still never emit a tool call — and every step of a run is a tool call, so that setup would look
 * connected and fail on the first task. Mika's answer (ProviderStore.kt:1016) is to ask the model to call one
 * no-argument tool; this is that probe with this app's own failure classification, plus the latency the settings page
 * shows.
 *
 * [ToolEcho]'s name and result are deliberately boring: the tool is a sandbox, it is never dispatched, and its only
 * job is to be something a model would plausibly call. The assertion a test makes is on the *request* — a legal tool
 * name and a structured parameter schema — and on the reply, a call whose arguments parse as a JSON object.
 */
sealed interface ToolProbeResult {
    /**
     * The model made a tool call: this setup can drive a task.
     *
     * [latencyMs] is the whole round trip; [toolName] and [argumentsJson] are what the model emitted, so the page can
     * say *which* tool it called rather than only that something happened.
     */
    data class ToolCalled(val latencyMs: Long, val toolName: String, val argumentsJson: String) : ToolProbeResult

    /**
     * Key and endpoint work, but the model answered in prose instead of calling the tool.
     *
     * Not a failure — the settings page must not tell the owner their key is wrong — but this setup cannot run a task:
     * a chat loop whose every step is a call has nothing to do with a model that only talks.
     */
    data class NoToolCall(val latencyMs: Long) : ToolProbeResult

    /**
     * A call arrived, and it was **not** this probe's: the model produced another tool or arguments that are not a
     * JSON object.
     *
     * Distinct from [NoToolCall] because the owner's next step differs: a prose answer means "this model does not do
     * tools", a wrong call means "this model's tool format is not what a task can send".
     */
    data class WrongTool(
        val latencyMs: Long,
        val toolName: String,
        val argumentsJson: String,
        /** True when the name differed; false when only the arguments were not a JSON object. */
        val wrongName: Boolean,
    ) : ToolProbeResult

    /**
     * The call failed, classified exactly as [ModelProbe.testConnection] classifies one.
     *
     * [latencyMs] is how long it took to fail, which is what tells "the host is unreachable" (seconds of connect
     * timeout) from "the key was refused" (a fast 401).
     */
    data class Failed(val reason: TestResult, val latencyMs: Long) : ToolProbeResult
}

/** What the probe asks for, and what it accepts. One place, so the request and the assertions cannot drift. */
data class ToolProbeSpec(
    /** The tool name the model must call. ASCII, no spaces: a provider rejects anything else. */
    val toolName: String = "get_time",
    val toolDescription: String = "Returns the current time.",
    /** A JSON Schema object; the probe asserts it is one before sending. */
    val parametersJsonSchema: String = """{"type":"object","properties":{}}""",
    val system: String = "This is a connection test. Call the get_time tool now. Do not answer with text.",
    val text: String = "What time is it? Use the get_time tool.",
    /**
     * The completion cap. Mika uses 1024 so a thinking model can spend its reasoning *and* still emit a call
     * (ProviderStore.kt:1656); a 16-token probe cap would truncate before any call.
     */
    val maxTokens: Int = 1_024,
    val timeoutMs: Long = 30_000L,
) {
    companion object {
        val DEFAULT = ToolProbeSpec()
    }
}

/**
 * The tool-call probe. A suspend function with no Compose dependency, like every other settings call.
 *
 * Never logs or returns the key: the transport's error body is redacted by [ModelProbe]'s own path, and the two
 * strings this returns are the model's tool name and arguments, which are model output.
 */
class ToolProbe(
    private val http: okhttp3.OkHttpClient? = null,
) {
    /**
     * Sends one request that carries [ToolProbeSpec.toolName] and asks the model to call it.
     *
     * [spec] is injectable so a test can use its own sandbox tool; production uses [ToolProbeSpec.DEFAULT], which is the
     * same `get_time` Mika uses, because a model's training makes that the call it makes most readily.
     */
    suspend fun probe(
        provider: String,
        baseUrl: String,
        model: String,
        key: String,
        spec: ToolProbeSpec = ToolProbeSpec.DEFAULT,
    ): ToolProbeResult {
        val started = System.nanoTime()
        fun elapsed(): Long = (System.nanoTime() - started) / 1_000_000

        if (!Providers.isUsable(baseUrl)) return ToolProbeResult.Failed(TestResult.NotFound, elapsed())
        val providerSpec = Providers.spec(provider)
        val normalizedBase = try {
            Providers.normalize(providerSpec, baseUrl)
        } catch (e: dev.pocketagent.model.ProviderUrlException) {
            return ToolProbeResult.Failed(TestResult.NotFound, elapsed())
        }
        val normalizedModel = Providers.normalizeModel(providerSpec, model)
        // A tool schema that is not a JSON object is our bug, not the provider's; refuse before a request is made so
        // the page cannot report "your key is wrong" for a malformed probe.
        val schema = try {
            JSONObject(spec.parametersJsonSchema)
        } catch (e: Exception) {
            return ToolProbeResult.Failed(TestResult.Unexpected(0), elapsed())
        }
        // A schema must say it describes an object; anything else is a string a provider cannot read as parameters.
        if (schema.optString("type") != "object") return ToolProbeResult.Failed(TestResult.Unexpected(0), elapsed())

        // The probe sends what a plan sends: streaming for the providers that stream (so a server that rejects
        // `stream_options` fails here rather than on the first task), and the same non-stream path otherwise.
        val streaming = ProviderClients.supportsStreaming(
            ModelSettings(providerSpec.id, normalizedBase, normalizedModel),
        )
        val request = ChatRequest(
            model = normalizedModel,
            messages = listOf(
                Message.System(spec.system),
                Message.User(listOf(Part.Text(spec.text))),
            ),
            tools = listOf(ToolSpec(spec.toolName, spec.toolDescription, spec.parametersJsonSchema)),
            stream = streaming,
            timeoutMs = spec.timeoutMs,
            // Ask for the call rather than leaving it to chance: this probe's whole question is whether the model can
            // emit one, and a provider that refuses "required" is still answered by its prose reply.
            requireToolUse = true,
            // The transport's strict check would reject a call whose arguments are not a JSON object before this
            // probe can look at it — and that is exactly the case the page must name "wrong tool format", not
            // "malformed reply". The probe validates the raw arguments itself below.
            lenientToolArguments = true,
        )
        val turn: Turn = try {
            val client = ProviderClients.create(
                ModelSettings(providerSpec.id, normalizedBase, normalizedModel),
                dev.pocketagent.secrets.PlannerCredential(key),
                spec.maxTokens,
                wire = http,
            )
            // `ChatClient`'s contract is blocking on purpose (a hand-written client and an SDK client both implement
            // it without coroutines), so the waiting happens off the caller's dispatcher and a cancellation
            // interrupts the wait rather than only the next suspension point.
            runInterruptible(Dispatchers.IO) { client.start(request).await() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: LlmError) {
            return ToolProbeResult.Failed(classify(e), elapsed())
        } catch (e: InterruptedIOException) {
            // A blocking client reports a timed-out call as an I/O interruption before it becomes an LlmError; the
            // settings page must show the same "timed out" it shows for a transport-level timeout.
            return ToolProbeResult.Failed(TestResult.Timeout, elapsed())
        } catch (e: Exception) {
            // A non-LlmError from a client is a refusal before any HTTP (an unusable URL, a header OkHttp refuses).
            // Classified like the probe's own zero case so the page shows one code rather than a stack trace — and
            // **never printed**: that message can quote the header value it refused, which is the credential.
            return ToolProbeResult.Failed(TestResult.Unexpected(0), elapsed())
        }

        // Which call counts, and why the check is not "any call":
        //
        //  - **the name must be the one we asked for.** A model that calls something else did not answer this question,
        //    and a page that showed "tools work" for it would be green on a setup no task can drive.
        //  - **the arguments must be a JSON object.** The schema asks for one; a provider that emits `null` or a bare
        //    string has a broken tool format even though a call arrived.
        return when (val call = turn.toolCalls.firstOrNull()) {
            null -> ToolProbeResult.NoToolCall(elapsed())
            else -> {
                val wrongName = call.name != spec.toolName
                val badArgs = runCatching { JSONObject(call.argumentsJson) }.isFailure
                if (wrongName || badArgs) {
                    ToolProbeResult.WrongTool(elapsed(), call.name, call.argumentsJson, wrongName = wrongName)
                } else {
                    ToolProbeResult.ToolCalled(elapsed(), call.name, call.argumentsJson)
                }
            }
        }
    }

    /**
     * [LlmError] → the settings page's classification, the same mapping [ModelProbe.testConnection] uses.
     *
     * A 400 that names the key is a bad key (Gemini and some proxies report it that way); a 400 that does not is an
     * unknown model or a refused parameter, which is [TestResult.NotFound] there and here.
     */
    private fun classify(e: LlmError): TestResult = when (e) {
        is LlmError.Http -> when (e.code) {
            401, 403 -> TestResult.BadKey
            402 -> TestResult.NoCredit
            404 -> TestResult.NotFound
            429 -> TestResult.RateLimited
            400 -> if (looksLikeBadKey(e.body)) TestResult.BadKey else TestResult.NotFound
            else -> TestResult.Unexpected(e.code)
        }
        is LlmError.Timeout -> TestResult.Timeout
        is LlmError.Tls -> TestResult.Tls
        is LlmError.Cancelled -> TestResult.Timeout
        else -> TestResult.Unexpected(0)
    }

    private fun looksLikeBadKey(body: String): Boolean {
        val lower = body.lowercase()
        return "api_key_invalid" in lower || "api key not valid" in lower || "invalid api key" in lower ||
            "incorrect api key" in lower
    }
}

/** One line a settings page can render without knowing the sealed type; kept here so the UI does not re-derive it. */
fun ToolProbeResult.describe(): String = when (this) {
    is ToolProbeResult.ToolCalled -> "tool_called:${toolName}:${latencyMs}"
    is ToolProbeResult.NoToolCall -> "no_tool_call:$latencyMs"
    is ToolProbeResult.WrongTool -> "wrong_tool:$toolName:$latencyMs"
    is ToolProbeResult.Failed -> "failed:${reason.javaClass.simpleName}:$latencyMs"
}

/**
 * The two legs of a connection test, as one three-way answer.
 *
 * Added for the review's P1-4: the settings page needs "works / connected-but-no-tools / fails", and the plain probe
 * ([ModelProbe.testConnection]) cannot say the middle one because it sends an empty `tools` array. This runs one
 * connectivity request first so a wrong key is still reported as a wrong key (rather than as "no tool call", which is
 * what a 401 looks like from a single combined probe), then the tool request.
 *
 * A probe never executes the tool: [ToolEcho] is a sandbox and the model's call is only read off the reply.
 */
suspend fun verifyToolCall(
    probe: ToolProbe,
    provider: String,
    baseUrl: String,
    model: String,
    key: String,
    spec: ToolProbeSpec = ToolProbeSpec.DEFAULT,
    connectivity: ModelProbe = ModelProbe(),
): dev.pocketagent.model.ProbeVerdict {
    val plain = connectivity.testConnection(provider, baseUrl, model, key)
    if (plain !is TestResult.Ok) return dev.pocketagent.model.ProbeVerdict.Fails(plain)
    return when (val call = probe.probe(provider, baseUrl, model, key, spec)) {
        is ToolProbeResult.ToolCalled ->
            dev.pocketagent.model.ProbeVerdict.Works(call.latencyMs, call.toolName)
        is ToolProbeResult.NoToolCall ->
            dev.pocketagent.model.ProbeVerdict.ToolsFailed(
                call.latencyMs, dev.pocketagent.model.ToolsFailure.NoToolCall,
            )
        is ToolProbeResult.WrongTool ->
            dev.pocketagent.model.ProbeVerdict.ToolsFailed(
                call.latencyMs,
                if (call.wrongName) dev.pocketagent.model.ToolsFailure.WrongTool
                else dev.pocketagent.model.ToolsFailure.MalformedArguments,
            )
        is ToolProbeResult.Failed -> dev.pocketagent.model.ProbeVerdict.Fails(call.reason)
    }
}
