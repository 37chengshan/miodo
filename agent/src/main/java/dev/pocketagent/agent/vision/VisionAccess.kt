package dev.pocketagent.agent.vision

import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.ProviderClients
import dev.pocketagent.model.ModelPair
import dev.pocketagent.model.ProviderCatalog
import dev.pocketagent.model.ModelSettings
import dev.pocketagent.secrets.PlannerCredential

/**
 * M06a: who may be shown a picture, and through which credential.
 *
 * The answer comes from the same snapshot the planner uses ([ModelPair]): its settings and its
 * [PlannerCredential]. There is deliberately no speech slot in this class or in [VisionAsk] — a vision request
 * authorized with the ASR key is not a wrong answer the owner would notice, it is a bill and a rejected call.
 * The type is the rule: `VisionAccess` cannot accept a `SpeechCredential` because it has no parameter of that type.
 *
 * A provider is only offered when its preset declares `vision = true`; probing with a real picture to discover
 * the answer would cost a screenshot out of the phone before the feature even decides it can run.
 */
class VisionAccess(
    private val planner: () -> ModelPair?,
    /** The seam a test replaces to see the credential, or to use a recording client. Production is [ProviderClients]. */
    private val create: (ModelSettings, PlannerCredential) -> ChatClient = { settings, credential ->
        ProviderClients.create(settings, credential, VisionAsk.MAX_TOKENS)
    },
    private val timeoutMs: Long = VisionAsk.DEFAULT_TIMEOUT_MS,
) {

    sealed interface Resolution {
        /** A provider that can see, built into a callable ask. [label] is "provider/model", never a credential. */
        class Ready(val label: String, val ask: (String, ByteArray) -> String) : Resolution {
            override fun toString(): String = "Ready($label)"
        }

        /** No picture may be sent; [reason] is the owner's next step. */
        data class None(val reason: Reason) : Resolution {
            override fun toString(): String = "None($reason)"
        }
    }

    enum class Reason {
        /** No usable planner pair at all (no key, an unusable address). */
        NO_PROVIDER,

        /** A provider exists but does not declare that it can read a picture. */
        NO_VISION_PROVIDER,

        /** A capable provider exists but its client could not be built (a key that does not decrypt, a bad address). */
        NO_KEY,
    }

    fun resolve(): Resolution {
        val pair = planner() ?: return Resolution.None(Reason.NO_PROVIDER)
        if (pair.settings.invalid) return Resolution.None(Reason.NO_PROVIDER)
        // The catalogue is the one provider table (SMC-M merged the app's picker into it), so vision is declared
        // there rather than in a second preset list.
        if (!ProviderCatalog.declaresVision(pair.settings.spec.id)) return Resolution.None(Reason.NO_VISION_PROVIDER)
        val client = runCatching { create(pair.settings, pair.key) }.getOrNull()
            ?: return Resolution.None(Reason.NO_KEY)
        return Resolution.Ready(
            label = "${pair.settings.provider}/${pair.settings.model}",
            ask = VisionAsk(client, pair.settings.model, timeoutMs)::ask,
        )
    }
}

/**
 * One question about one picture.
 *
 * A locator answer is a small JSON object or a yes/no: one user message (instructions + the PNG), no tools, no
 * streaming, a few hundred output tokens. The credential is held by the client [VisionAccess] built; this class
 * writes the request and never sees a key.
 */
class VisionAsk(
    private val client: ChatClient,
    private val model: String,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) {

    /** An empty answer is [LlmError.Empty]: a model that said nothing did not answer "not found". */
    fun ask(prompt: String, image: ByteArray): String {
        val turn = client.start(request(prompt, image, model, timeoutMs)).await()
        return turn.text?.trim()?.takeIf { it.isNotEmpty() } ?: throw LlmError.Empty()
    }

    companion object {
        /** Plenty for one box or one yes/no. */
        const val MAX_TOKENS = 512

        /** Per call; a locate makes two, so a slow provider can spend most of a step's allowance. */
        const val DEFAULT_TIMEOUT_MS = 20_000L

        fun request(prompt: String, image: ByteArray, model: String, timeoutMs: Long): ChatRequest = ChatRequest(
            model = model,
            messages = listOf(
                Message.User(
                    listOf(
                        Part.Text(prompt),
                        // PNG: the capture path produces it and re-encoding would be a second lossy step on the
                        // small text the model is being asked to read.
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
