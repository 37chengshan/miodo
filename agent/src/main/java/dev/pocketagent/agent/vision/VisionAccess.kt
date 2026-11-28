package dev.pocketagent.agent.vision

import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.ProviderClients
import dev.pocketagent.model.ModelPair
import dev.pocketagent.model.ModelSettings
import dev.pocketagent.model.ModelSettingsState
import dev.pocketagent.model.ThinkingDepth
import dev.pocketagent.model.ProviderCatalog
import dev.pocketagent.secrets.PlannerCredential
import dev.pocketagent.secrets.SecretState
import dev.pocketagent.secrets.SecretStore

/**
 * M06a: who may be shown a picture, and through which credential.
 *
 * The answer comes from the same snapshot the planner uses ([ModelPair]): its settings and its
 * [PlannerCredential]. There is deliberately no speech slot in this class or in [VisionAsk] — a vision request
 * authorized with the ASR key is not a wrong answer the owner would notice, it is a bill and a rejected call.
 * The type is the rule: `VisionAccess` cannot accept a `SpeechCredential` because it has no parameter of that type.
 *
 * A provider is only offered when the **vision role** names it (M3). That is the owner's own answer to "what may
 * look at a screenshot", so it is never inferred from a capability flag: a screenshot costs a real call, and a
 * provider that would reject one is not worth finding out about that way. The role may name any account, including
 * the main one — "same as the main model" is a first-class case — and the account's own vision declaration is what
 * decides whether that model accepts a picture at all.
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
        // The owner's own declaration is the answer for an endpoint the catalogue cannot know; with none, the
        // catalogue's flag decides. Both halves agree with [dev.pocketagent.llm.ProviderClients.supportsImages].
        if (!(pair.settings.vision ?: ProviderCatalog.declaresVision(pair.settings.provider))) {
            return Resolution.None(Reason.NO_VISION_PROVIDER)
        }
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

/**
 * M3: who may be shown a screenshot, read from the **vision role** rather than from the main model.
 *
 * The role is the owner's answer — "off" (the default), "same as the main model", or one named model on one named
 * account — and each of those resolves to a different pair of (settings, credential slot). This is the one place
 * that turns the role into the [ModelPair] a [VisionAccess] understands, so the question "may a picture leave the
 * phone" is answered by one lookup and never by a second opinion about capabilities.
 */
object VisionRoleAccess {

    /** The pair the vision role names, or null when the role is off, unset, or points at something that is gone. */
    fun pair(state: ModelSettingsState, secrets: SecretStore, thinkingDepth: ThinkingDepth = ThinkingDepth.Deep): ModelPair? =
        synchronized(ModelPair.LOCK) {
            val resolved = state.vision ?: return null
            val account = resolved.account
            if (account.baseUrl.isBlank()) return null
            when (val secret = runCatching { secrets.state(account.keySlot) }.getOrDefault(SecretState.Absent)) {
                // A local server legitimately has no key; anything else does not.
                SecretState.Absent -> if (account.needsKey) null else ModelPair(
                    resolved.settings(thinkingDepth),
                    PlannerCredential(""),
                )
                SecretState.Unreadable -> null
                is SecretState.Readable -> ModelPair(
                    resolved.settings(thinkingDepth),
                    PlannerCredential(secret.value.ifBlank { "" }),
                )
            }
        }
}
