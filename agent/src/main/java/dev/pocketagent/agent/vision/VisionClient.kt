package dev.pocketagent.agent.vision

import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part

/**
 * W1e: one question about one picture, on the model the owner configured at runtime.
 *
 * The key never appears here: it is held by the client [VisionRuntime] built from the app's own stores, and this
 * class only writes the request. No default endpoint, model or credential exists in the code — with nothing
 * configured, [VisionRuntime.resolve] refuses and nothing is sent.
 *
 * The request shape is the whole contract: a single user message with the instructions and the PNG, no tools, no
 * streaming. A locator answer is a small JSON object or a yes/no, so [MAX_TOKENS] is a few hundred and the call is
 * one round trip.
 */
class VisionClient(
    private val client: ChatClient,
    private val model: String,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) {

    /**
     * Asks and returns the model's text.
     *
     * An empty answer is [LlmError.Empty], which the locator maps to `Unavailable`: a model that said nothing did
     * not say "not found", and treating it as one would tell the owner the control is missing when nobody looked.
     */
    fun ask(prompt: String, image: ByteArray): String {
        val turn = client.start(request(prompt, image, model, timeoutMs)).await()
        return turn.text?.trim()?.takeIf { it.isNotEmpty() } ?: throw LlmError.Empty()
    }

    companion object {
        /** Plenty for one box or one yes/no; a picture request does not need a completion budget. */
        const val MAX_TOKENS = 512

        /**
         * Per call. The locator makes two, so a slow provider can spend most of a step's allowance — which is
         * honest: the alternative is a confirmation pass that is skipped when the provider is slow, and an
         * unconfirmed box is exactly what the second look exists to catch.
         */
        const val DEFAULT_TIMEOUT_MS = 20_000L

        /** The one request shape a picture question takes, separate so a test can assert it without a network. */
        fun request(prompt: String, image: ByteArray, model: String, timeoutMs: Long): ChatRequest = ChatRequest(
            model = model,
            messages = listOf(
                Message.User(
                    listOf(
                        Part.Text(prompt),
                        // PNG, because the capture path produces PNG and re-encoding would be a second lossy step
                        // on a picture whose small text the model is being asked to read.
                        Part.Image(image, mime = "image/png"),
                    ),
                ),
            ),
            tools = emptyList(),
            stream = false,
            timeoutMs = timeoutMs,
        )
    }
}
