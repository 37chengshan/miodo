package dev.pocketagent.llm

import dev.pocketagent.agent.NetworkStallState
import dev.pocketagent.llm.anthropic.AnthropicChatClient
import dev.pocketagent.llm.anthropic.AnthropicProtocol
import dev.pocketagent.llm.gemini.GeminiChatClient
import dev.pocketagent.llm.gemini.GeminiProtocol
import dev.pocketagent.llm.http.WireRequestSpec
import dev.pocketagent.llm.okhttp.OkHttpChatClient
import dev.pocketagent.llm.okhttp.RequestJson
import dev.pocketagent.model.ApiFlavor
import dev.pocketagent.model.ModelSettings
import dev.pocketagent.model.ProviderSpec
import dev.pocketagent.model.ProviderUrlException
import dev.pocketagent.model.Providers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request

/**
 * Picks the adapter for a provider. One place, so the planner and the settings page can never
 * disagree about which wire format an id means.
 */
object ProviderClients {

    /**
     * The completion budget for one plan.
     *
     * It used to be 1024, sized for "a tiny JSON object". The vivo run (11-23 05:32) showed the other use of the
     * same request: the owner asks what apps are on the phone, the model answers in prose with the list, the reply
     * runs into the cap and is cut mid-sentence — and a truncated reply cannot be a plan, so the owner read "the
     * model's reply was unreadable". 4096 leaves room for a long list plus the reasoning tokens a thinking model
     * spends before the answer, and is still small enough to bound one call's cost.
     */
    const val PLANNER_MAX_TOKENS = 4096

    /** A connectivity check asks for a few tokens, never a real answer. */
    const val PROBE_MAX_TOKENS = 16

    /**
     * Whether this provider's adapter can stream. Only the OpenAI-compatible client does; Anthropic
     * and Gemini have no SSE path yet, so the planner must ask them for a non-stream request (their
     * shared transport rejects `stream = true` before any HTTP).
     */
    fun supportsStreaming(settings: ModelSettings): Boolean = settings.spec.flavor == ApiFlavor.OpenAi

    /**
     * Whether a picture may be sent to this settings' model.
     *
     * The owner's own declaration wins ([ModelSettings.vision]): a custom or self-hosted endpoint is exactly the case
     * the catalogue cannot know, and the owner is the only one who can say. With nothing declared, the catalogue's
     * per-provider flag answers — including for a custom entry, which defaults to "no" rather than to a guess.
     * (M3: a custom provider used to answer `true` here while [VisionAccess] answered "no vision provider", so the
     * planner offered the feature and the fallback then refused every picture.)
     */
    fun supportsImages(settings: ModelSettings): Boolean =
        settings.vision ?: dev.pocketagent.model.ProviderCatalog.declaresVision(settings.provider)

    /**
     * Whether the request may carry `reasoning_effort`.
     *
     * It is a DeepSeek parameter, and the provider id and the base URL are edited independently: with
     * DeepSeek selected and a generic OpenAI-compatible server pasted in, the server receives an
     * unknown field and can reject the very first request. So the id is necessary but not sufficient —
     * the normalized host must be DeepSeek's own. A proxy in front of DeepSeek is reached through the
     * custom provider id, where no such field is sent.
     */
    fun wantsReasoningEffort(spec: ProviderSpec, baseUrl: String): Boolean {
        if (spec.id != Providers.DEEPSEEK) return false
        val host = runCatching {
            Providers.normalize(spec, baseUrl).toHttpUrl().host
        }.getOrNull() ?: return false
        return host == DEEPSEEK_HOST
    }

    /** DeepSeek's API host, taken from its own spec so the two cannot drift apart. */
    private val DEEPSEEK_HOST: String by lazy {
        runCatching { Providers.spec(Providers.DEEPSEEK).defaultBaseUrl.toHttpUrl().host }.getOrDefault("")
    }

    /**
     * Dedicated streaming stall budgets for vision calls (`phone_describe`, `phone_find_visually`).
     * Keeping `VISION_IDLE_TIMEOUT_MS > VISION_FIRST_BYTE_TIMEOUT_MS` ensures a slow first byte is never
     * preempted by an earlier idle timeout (which previously cut off at 18 s/20 s and skipped half-open recovery).
     * Never shorter than the agent loop's own budgets ([STREAM_FIRST_BYTE_TIMEOUT_MS] / [STREAM_IDLE_TIMEOUT_MS]).
     */
    const val VISION_FIRST_BYTE_TIMEOUT_MS = 35_000L
    const val VISION_IDLE_TIMEOUT_MS = 35_000L

    /**
     * Client for vision lookups (`phone_describe`, `phone_find_visually`).
     *
     * Reasoning models behind OpenAI-compatible gateways (such as `deepseek-v4.1-flash-eco`) default to deep
     * reasoning when `reasoning_effort` is omitted or set to `high`, spending 20-115 s on reasoning tokens and
     * returning empty choices or timing out on a screenshot. For vision calls, send explicit `reasoning_effort: "none"`
     * unless [respectExplicitLevel] is true and the owner picked a dedicated non-off level for the vision role,
     * with automatic 400 fallback `"none"` -> `"low"` -> omitted for gateways that reject `"none"`.
     */
    fun createForVision(
        settings: ModelSettings,
        apiKey: dev.pocketagent.secrets.PlannerCredential,
        maxTokens: Int = PLANNER_MAX_TOKENS,
        wire: okhttp3.OkHttpClient? = null,
        respectExplicitLevel: Boolean = true,
        firstByteTimeoutMs: Long = VISION_FIRST_BYTE_TIMEOUT_MS,
        idleTimeoutMs: Long = VISION_IDLE_TIMEOUT_MS,
    ): ChatClient {
        val spec = settings.spec
        if (spec.flavor != ApiFlavor.OpenAi) {
            return create(settings, apiKey, maxTokens = maxTokens, wire = wire)
        }
        val key = apiKey.value
        val base = Providers.normalize(spec, settings.baseUrl)
        if (key.isNotBlank() && !Providers.isCredentialSafe(base)) {
            throw ProviderUrlException("a credential is not allowed on this transport")
        }
        val explicit = settings.reasoningLevel?.takeIf { respectExplicitLevel }
        val explicitEffort = explicit?.let { dev.pocketagent.model.ReasoningWire.openAiEffort(it) }
        val (effort, fallbacks) = if (explicitEffort != null) {
            explicitEffort to listOf("low")
        } else {
            "none" to listOf("low")
        }
        return OkHttpChatClient(
            base,
            key,
            http = wire ?: OkHttpChatClient.defaultHttpClient(),
            reasoningEffort = effort,
            retryWithoutReasoningEffort = true,
            reasoningEffortFallbacks = fallbacks,
            idleTimeoutMs = idleTimeoutMs,
            firstByteTimeoutMs = firstByteTimeoutMs,
            slowThresholdMs = STREAM_SLOW_THRESHOLD_MS,
            maxStallRetries = STREAM_STALL_RETRIES,
        )
    }

    /**
     * Client for Mika's main and fallback agent-loop turns.
     *
     * Reasoning models behind OpenAI-compatible gateways (such as `deepseek-v4.1-flash-eco`) default to deep
     * reasoning when `reasoning_effort` is omitted or left at `high`, burning 10-40 s per step (147-174 s across a
     * 10-step run) on reasoning tokens. Align with Mika/PhoneGo fast turn latency: send explicit
     * `reasoning_effort: "none"` when the owner has not chosen a per-model level (or explicitly picked `"none"` / off),
     * with automatic 400 fallback `"none"` -> `"low"` -> omitted for gateways that reject `"none"`. Any explicit
     * non-off level the owner chose (`low`, `medium`, `high`, `max`) is honoured verbatim.
     */
    fun createForAgentLoop(
        settings: ModelSettings,
        apiKey: dev.pocketagent.secrets.PlannerCredential,
        maxTokens: Int = PLANNER_MAX_TOKENS,
        wire: okhttp3.OkHttpClient? = null,
        slowThresholdMs: Long = STREAM_SLOW_THRESHOLD_MS,
        onStallStateChanged: ((NetworkStallState?) -> Unit)? = null,
    ): ChatClient {
        val spec = settings.spec
        if (spec.flavor != ApiFlavor.OpenAi) {
            return create(
                settings,
                apiKey,
                maxTokens = maxTokens,
                wire = wire,
                slowThresholdMs = slowThresholdMs,
                onStallStateChanged = onStallStateChanged,
            )
        }
        val key = apiKey.value
        val base = Providers.normalize(spec, settings.baseUrl)
        if (key.isNotBlank() && !Providers.isCredentialSafe(base)) {
            throw ProviderUrlException("a credential is not allowed on this transport")
        }
        if (!(wantsReasoningEffort(spec, base) || spec.id == Providers.CUSTOM)) {
            return create(
                settings,
                apiKey,
                maxTokens = maxTokens,
                wire = wire,
                slowThresholdMs = slowThresholdMs,
                onStallStateChanged = onStallStateChanged,
            )
        }
        val explicit = settings.reasoningLevel
        val explicitEffort = explicit?.let { dev.pocketagent.model.ReasoningWire.openAiEffort(it) }
        val (effort, fallbacks) = if (explicitEffort != null) {
            explicitEffort to if (explicitEffort == "low") emptyList() else listOf("low")
        } else {
            "none" to listOf("low")
        }
        return OkHttpChatClient(
            base,
            key,
            http = wire ?: OkHttpChatClient.defaultHttpClient(),
            reasoningEffort = effort,
            retryWithoutReasoningEffort = true,
            reasoningEffortFallbacks = fallbacks,
            idleTimeoutMs = STREAM_IDLE_TIMEOUT_MS,
            firstByteTimeoutMs = STREAM_FIRST_BYTE_TIMEOUT_MS,
            slowThresholdMs = slowThresholdMs,
            onStallStateChanged = onStallStateChanged,
            maxStallRetries = STREAM_STALL_RETRIES,
        )
    }

    /** The client the planner uses; [settings] has already been normalized or is normalized here. */
    fun create(
        settings: ModelSettings,
        apiKey: dev.pocketagent.secrets.PlannerCredential,
        maxTokens: Int = PLANNER_MAX_TOKENS,
        /**
         * Optional transport, for a test that has to see the request without a network.
         *
         * Production passes nothing and gets the shared client; a replay passes a spy, which is how the isolation
         * test can read every header and body a plan or a vision call would send.
         */
        wire: okhttp3.OkHttpClient? = null,
        slowThresholdMs: Long = STREAM_SLOW_THRESHOLD_MS,
        onStallStateChanged: ((NetworkStallState?) -> Unit)? = null,
    ): ChatClient {
        // The credential is a type so a speech key cannot be passed here; on the wire it is still a string.
        val key = apiKey.value
        val spec = settings.spec
        val base = Providers.normalize(spec, settings.baseUrl)
        // The runtime half of the transport rule. A persisted account or legacy document may predate the save
        // checks; neither engine may build a client that would send its key over public plain HTTP.
        if (key.isNotBlank() && !Providers.isCredentialSafe(base)) {
            throw ProviderUrlException("a credential is not allowed on this transport")
        }
        val model = Providers.normalizeModel(spec, settings.model)
        // M5: the level a request carries is one decision, made here. The owner's own choice for this (provider, model)
        // wins; otherwise the three-way shortcut becomes an effort for the providers whose field is an effort, and
        // nothing at all is sent where a protocol has a numeric field (Gemini keeps its family table, Anthropic sends
        // no thinking field until the owner picks one — sending a guessed budget is a rejected request).
        val explicit = settings.reasoningLevel
        return when (spec.flavor) {
            // DeepSeek takes reasoning_effort; the other OpenAI-compatible providers must not receive
            // an unknown field, so it is set from the provider id and the endpoint, not the flavor.
            ApiFlavor.OpenAi -> OkHttpChatClient(
                base,
                key,
                http = wire ?: OkHttpChatClient.defaultHttpClient(),
                // An explicit `none` is "off", and there is no such effort: the field is omitted so the provider's
                // own default applies, which is what an owner who pressed 关 asked for.
                reasoningEffort = (explicit?.let { dev.pocketagent.model.ReasoningWire.openAiEffort(it) }
                    ?: settings.thinkingDepth.effort.takeIf { explicit == null }).takeIf {
                    wantsReasoningEffort(spec, base) || spec.id == Providers.CUSTOM
                },
                retryWithoutReasoningEffort = spec.id == Providers.CUSTOM,
                idleTimeoutMs = STREAM_IDLE_TIMEOUT_MS,
                firstByteTimeoutMs = STREAM_FIRST_BYTE_TIMEOUT_MS,
                slowThresholdMs = slowThresholdMs,
                onStallStateChanged = onStallStateChanged,
                maxStallRetries = STREAM_STALL_RETRIES,
            )
            ApiFlavor.Anthropic -> AnthropicChatClient(base, key, maxTokens, reasoningLevel = explicit)
            ApiFlavor.Gemini -> GeminiChatClient(
                base,
                key,
                maxTokens,
                thinkingDepth = settings.thinkingDepth,
                reasoningLevel = explicit,
            )
        }
    }

    /**
     * The request-shaping half of the same protocol, for one-off requests that need a status code.
     * [tokenLimitParam] names the OpenAI field that caps the completion: `max_tokens` for the
     * classic shape, `max_completion_tokens` for reasoning models that reject the former. The other
     * flavors have one fixed field and ignore it.
     *
     * [baseUrl] is the value a plan would use: `reasoning_effort` is added exactly when
     * [wantsReasoningEffort] says a plan would add it, so the probe cannot pass with a shape the
     * first plan does not send.
     */
    fun requestSpec(
        spec: ProviderSpec,
        apiKey: dev.pocketagent.secrets.PlannerCredential,
        maxTokens: Int = PROBE_MAX_TOKENS,
        tokenLimitParam: String = MAX_TOKENS,
        /** Same shape as planning: the probe must not pass where the first plan fails. */
        stream: Boolean = false,
        baseUrl: String = spec.defaultBaseUrl,
    ): WireRequestSpec {
        if (apiKey.value.isNotBlank() && !Providers.isCredentialSafe(baseUrl)) {
            throw ProviderUrlException("a credential is not allowed on this transport")
        }
        return when (spec.flavor) {
            ApiFlavor.OpenAi -> OpenAiRequest(
                apiKey.value,
                maxTokens,
                tokenLimitParam,
                stream && wantsReasoningEffort(spec, baseUrl),
            )
            ApiFlavor.Anthropic -> AnthropicProtocol(apiKey.value, maxTokens)
            ApiFlavor.Gemini -> GeminiProtocol(apiKey.value, maxTokens)
        }
    }

    const val MAX_TOKENS = "max_tokens"
    const val MAX_COMPLETION_TOKENS = "max_completion_tokens"

    /** B5: 35s TTFB ceiling (fits reasoning first-token latency), 25s inter-chunk silence ceiling, 12s slow indicator. */
    const val STREAM_FIRST_BYTE_TIMEOUT_MS = 35_000L
    const val STREAM_IDLE_TIMEOUT_MS = 25_000L
    const val STREAM_SLOW_THRESHOLD_MS = 12_000L
    const val STREAM_STALL_RETRIES = 1

    /** tt's choice for DeepSeek (measured 2026-11-18: accepted, ~1.85 s, ~730 characters of reasoning). */
    const val REASONING_EFFORT_HIGH = "high"

    /**
     * The OpenAI shape, reusing the OpenAI adapter's encoder so a probe sends what a plan sends,
     * plus the small completion cap a probe wants (the planner's request has no cap of its own).
     */
    private class OpenAiRequest(
        private val apiKey: String,
        private val maxTokens: Int,
        private val tokenLimitParam: String,
        private val reasoningEffort: Boolean,
    ) : WireRequestSpec {
        override fun redact(text: String): String = dev.pocketagent.llm.http.redactSecret(text, apiKey)

        override fun endpointPath(model: String): String = "chat/completions"

        override fun applyHeaders(builder: Request.Builder) {
            // A blank key means "no key" (local OpenAI-compatible servers); not "Bearer ".
            if (apiKey.isNotBlank()) builder.header("Authorization", "Bearer $apiKey")
        }

        override fun encode(request: ChatRequest): String {
            val json = org.json.JSONObject(
                RequestJson.encode(request, if (reasoningEffort) REASONING_EFFORT_HIGH else null),
            )
            if (maxTokens > 0) json.put(tokenLimitParam, maxTokens)
            return json.toString()
        }
    }
}
