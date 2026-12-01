package dev.pocketagent.agent.vision

import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.LlmError
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.ProviderClients
import dev.pocketagent.model.ModelPair
import dev.pocketagent.model.ModelRunSnapshot
import dev.pocketagent.model.ModelSettings
import dev.pocketagent.model.ModelSnapshots
import dev.pocketagent.model.ProviderCatalog
import dev.pocketagent.model.RoleBinding
import dev.pocketagent.secrets.PlannerCredential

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
        ProviderClients.createForVision(settings, credential, VisionAsk.MAX_TOKENS)
    },
    private val timeoutMs: Long = VisionAsk.DEFAULT_TIMEOUT_MS,
) {

    sealed interface Resolution {
        /** A provider that can see, built into a callable ask. [label] is "provider/model", never a credential. */
        class Ready(
            val label: String,
            val ask: (String, ByteArray) -> String,
        ) : Resolution {
            internal var askWithSystem: ((system: String, prompt: String, image: ByteArray) -> String)? = null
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
        val visionAsk = VisionAsk(
            client = client,
            model = pair.settings.model,
            timeoutMs = timeoutMs,
            stream = ProviderClients.supportsStreaming(pair.settings),
        )
        return Resolution.Ready(
            label = "${pair.settings.provider}/${pair.settings.model}",
            ask = visionAsk::ask,
        ).apply {
            askWithSystem = visionAsk::ask
        }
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
    private val stream: Boolean = false,
) {

    /** An empty answer is [LlmError.Empty]: a model that said nothing did not answer "not found". */
    fun ask(prompt: String, image: ByteArray): String = ask(system = "", prompt = prompt, image = image)

    /** Splits [system] into its own system message when non-blank so providers can reuse prompt cache. */
    fun ask(system: String, prompt: String, image: ByteArray): String {
        val turn = client.start(request(prompt, image, model, timeoutMs, stream = stream, system = system)).await()
        return turn.text?.trim()?.takeIf { it.isNotEmpty() } ?: throw LlmError.Empty()
    }

    companion object {
        /** Plenty for one box or one yes/no. */
        const val MAX_TOKENS = 512

        /** Per call ceiling; streaming + `reasoning_effort: "none"` normally answers in 4-6 s, 35 s covers spikes. */
        const val DEFAULT_TIMEOUT_MS = 35_000L

        fun request(
            prompt: String,
            image: ByteArray,
            model: String,
            timeoutMs: Long,
            stream: Boolean = false,
            system: String = "",
        ): ChatRequest = ChatRequest(
            model = model,
            messages = buildList {
                if (system.isNotBlank()) add(Message.System(system.trim()))
                add(
                    Message.User(
                        listOf(
                            Part.Text(prompt),
                            // Sent as captured (no second lossy step); the helper sends JPEG since 11-30, so name the bytes.
                            Part.Image(
                                image,
                                mime = if (image.size >= 3 && image[0] == 0xFF.toByte() && image[1] == 0xD8.toByte()) {
                                    "image/jpeg"
                                } else {
                                    "image/png"
                                },
                            ),
                        ),
                    ),
                )
            },
            tools = emptyList(),
            stream = stream,
            timeoutMs = timeoutMs,
        )
    }
}

/**
 * P0-1a/P1: the vision access one run may use, built from the snapshot frozen when the run started.
 *
 * The binding is the snapshot's vision role, not a fresh account-table read. Every [VisionAccess.resolve] asks
 * [ModelSnapshots.pairOf] for that binding's credential, which checks under the store's own lock that the account still
 * has the address and wire format the binding froze before it reads the key: an A→B edit between the role choice and
 * the slot read yields no pair and therefore no request. The settings are the binding's own, so the vision role's
 * named reasoning level (and its depth) reach the wire instead of a hardcoded [dev.pocketagent.model.ThinkingDepth.Deep].
 */
internal fun visionAccessFor(
    snapshots: ModelSnapshots,
    snapshot: ModelRunSnapshot,
    /** A test replaces this to capture the settings/credential; production is ProviderClients. */
    create: ((ModelSettings, PlannerCredential) -> ChatClient)? = null,
): VisionAccess {
    val binding = snapshot.vision as? RoleBinding.Ready
    return VisionAccess(
        planner = { binding?.let { resolved -> runCatching { snapshots.pairOf(resolved) }.getOrNull() } },
        create = create ?: { settings, credential ->
            ProviderClients.createForVision(
                settings = settings,
                apiKey = credential,
                maxTokens = VisionAsk.MAX_TOKENS,
                respectExplicitLevel = !snapshot.visionIsMain,
            )
        },
    )
}
