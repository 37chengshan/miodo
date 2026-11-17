package dev.pocketagent.llm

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
import dev.pocketagent.model.Providers
import okhttp3.Request

/**
 * Picks the adapter for a provider. One place, so the planner and the settings page can never
 * disagree about which wire format an id means.
 */
object ProviderClients {

    /** Enough for the planner's one JSON object; the reply is tiny. */
    const val PLANNER_MAX_TOKENS = 1024

    /** A connectivity check asks for a few tokens, never a real answer. */
    const val PROBE_MAX_TOKENS = 16

    /** The client the planner uses; [settings] has already been normalized or is normalized here. */
    fun create(settings: ModelSettings, apiKey: String, maxTokens: Int = PLANNER_MAX_TOKENS): ChatClient {
        val spec = settings.spec
        val base = Providers.normalize(spec, settings.baseUrl)
        val model = Providers.normalizeModel(spec, settings.model)
        return when (spec.flavor) {
            ApiFlavor.OpenAi -> OkHttpChatClient(base, apiKey)
            ApiFlavor.Anthropic -> AnthropicChatClient(base, apiKey, maxTokens)
            ApiFlavor.Gemini -> GeminiChatClient(base, apiKey, maxTokens)
        }
    }

    /**
     * The request-shaping half of the same protocol, for one-off requests that need a status code.
     * [tokenLimitParam] names the OpenAI field that caps the completion: `max_tokens` for the
     * classic shape, `max_completion_tokens` for reasoning models that reject the former. The other
     * flavors have one fixed field and ignore it.
     */
    fun requestSpec(
        spec: ProviderSpec,
        apiKey: String,
        maxTokens: Int = PROBE_MAX_TOKENS,
        tokenLimitParam: String = MAX_TOKENS,
    ): WireRequestSpec = when (spec.flavor) {
        ApiFlavor.OpenAi -> OpenAiRequest(apiKey, maxTokens, tokenLimitParam)
        ApiFlavor.Anthropic -> AnthropicProtocol(apiKey, maxTokens)
        ApiFlavor.Gemini -> GeminiProtocol(apiKey, maxTokens)
    }

    const val MAX_TOKENS = "max_tokens"
    const val MAX_COMPLETION_TOKENS = "max_completion_tokens"

    /**
     * The OpenAI shape, reusing the OpenAI adapter's encoder so a probe sends what a plan sends,
     * plus the small completion cap a probe wants (the planner's request has no cap of its own).
     */
    private class OpenAiRequest(
        private val apiKey: String,
        private val maxTokens: Int,
        private val tokenLimitParam: String,
    ) : WireRequestSpec {
        override fun redact(text: String): String = dev.pocketagent.llm.http.redactSecret(text, apiKey)

        override fun endpointPath(model: String): String = "chat/completions"

        override fun applyHeaders(builder: Request.Builder) {
            // A blank key means "no key" (local OpenAI-compatible servers); not "Bearer ".
            if (apiKey.isNotBlank()) builder.header("Authorization", "Bearer $apiKey")
        }

        override fun encode(request: ChatRequest): String {
            val json = org.json.JSONObject(RequestJson.encode(request))
            if (maxTokens > 0) json.put(tokenLimitParam, maxTokens)
            return json.toString()
        }
    }
}
