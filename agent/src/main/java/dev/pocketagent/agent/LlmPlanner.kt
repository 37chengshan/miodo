package dev.pocketagent.agent

import android.content.Context
import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.ProviderClients
import dev.pocketagent.llm.StopReason
import dev.pocketagent.llm.TurnListener
import dev.pocketagent.model.ModelConfigStore
import dev.pocketagent.model.ModelPair
import dev.pocketagent.model.ModelPairState
import dev.pocketagent.model.ModelSettings
import dev.pocketagent.model.ModelStorage
import dev.pocketagent.secrets.SecretStore
import org.json.JSONException
import org.json.JSONObject

/**
 * The real planner. Settings and the key are read from their stores on **every** plan, so saving a
 * new key, model or provider takes effect for the next message without restarting anything. The key
 * is handed straight to the adapter's header and appears in no log, message or `toString`.
 */
class LlmPlanner(
    private val config: ModelConfigStore,
    private val secrets: SecretStore,
    private val createClient: (ModelSettings, String) -> ChatClient = { settings, key -> ProviderClients.create(settings, key) },
) : Planner {

    constructor(context: Context) : this(ModelStorage.config(context), ModelStorage.secrets(context))

    companion object {
        /**
         * Streaming budget: 15 s to the first byte, 15 s of silence after that, and 60 s in total
         * (spec clause 4). A reasoning model can think for a while before its first JSON byte.
         */
        const val STREAM_TIMEOUT_MS = 60_000L

        /**
         * The model's instructions, in one place and deliberately not a string resource: see [ModelPrompts].
         * Kept as delegating members so the planner's own code reads as it did.
         */
        fun reasoningLanguage(locale: String): String = ModelPrompts.reasoningLanguage(locale)

        fun plannerSystemPrompt(language: String, knowledge: String? = null): String =
            ModelPrompts.plannerSystem(language, knowledge)
    }

    override fun plan(userText: String, context: PlanContext): AgentPlan {
        // Settings and key are one snapshot: never the new address with the previous key. An
        // unusable stored address or an unreadable key means "do not send", never "use a default".
        val pair = when (val state = ModelPair.state(config, secrets)) {
            is ModelPairState.Ready -> state.pair
            ModelPairState.NoKey -> throw PlannerUnavailable("LLM not configured")
            ModelPairState.NeedsRepair -> throw PlannerUnavailable("model settings need repair")
        }
        val settings = pair.settings
        val client = createClient(settings, pair.key)
        // Only the OpenAI-compatible adapter streams. Anthropic and Gemini reject stream=true before
        // sending anything, so they plan without live reasoning; the Turn still fills the row at the end.
        val streaming = ProviderClients.supportsStreaming(settings)
        val request = ChatRequest(
            model = settings.model,
            messages = listOf(
                Message.System(plannerSystemPrompt(context.language, context.knowledge)),
                Message.User(listOf(Part.Text(userText))),
            ),
            tools = emptyList(),
            // Streaming: the reasoning arrives while the answer is being written, so the thought row
            // can show it live. A provider that sends no reasoning simply never calls the listener.
            stream = streaming,
            timeoutMs = STREAM_TIMEOUT_MS,
        )
        var deliveredLive = false
        val listener = object : TurnListener {
            override fun onReasoning(piece: String) {
                deliveredLive = true
                context.reasoning(piece)
            }
        }
        val turn = if (streaming) client.start(request, listener).await() else client.start(request).await()
        // A provider with no live pieces gets its row filled from the finished Turn, so an Anthropic
        // or Gemini plan still shows what the model thought. A streaming provider that delivered
        // nothing (a proxy that dropped them) is filled the same way; a streaming one that did
        // deliver must not repeat the whole text as a second piece.
        if (!deliveredLive) turn.reasoning?.takeIf { it.isNotEmpty() }?.let(context.reasoning)
        return PlannerJson.parse(turn.text, turn.stop, context)
    }
}

/**
 * Deterministic planner for tests / when the model is unavailable.
 *
 * The demo sentence is not copy of its own: it is the same plan the preview shows, written in whatever language
 * [texts] speaks, so an English phone does not answer with Chinese.
 */
class FixedPlanner(
    private val plan: AgentPlan? = null,
    private val texts: Texts,
) : Planner {
    /** Preview/debug without a Context, and unit tests: English copy, never the app's Chinese default. */
    constructor() : this(plan = null, texts = FixedTexts)

    override fun plan(userText: String, context: PlanContext): AgentPlan =
        (plan ?: DemoTexts.planWithApproval(texts)).copy(body = userText)
}


object PlannerJson {
    fun parse(text: String?, stop: StopReason, context: PlanContext): AgentPlan {
        if (stop != StopReason.EndTurn) throw PlannerUnavailable("planner did not finish normally")
        if (text == null) throw PlannerUnavailable("empty planner response")
        val json = try {
            JSONObject(text.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim())
        } catch (e: JSONException) {
            throw PlannerUnavailable("planner sent invalid JSON")
        }
        fun required(name: String): String {
            val value = json.opt(name)
            if (value !is String || value.isBlank()) throw PlannerUnavailable("planner missing $name")
            return value
        }

        /** A field only some tasks have: absent, null or blank all mean "this task does not have one". */
        fun optional(name: String): String = (json.opt(name) as? String)?.trim().orEmpty()
        // `to` and `body` belong to a *send* task, and only a send task may name a recipient.
        //
        // Both used to be required, so a model asked to "open Settings and look at Wi-Fi" had to invent a
        // recipient to satisfy the schema — and the session then announced the task as a message being sent
        // to "Wi-Fi settings screen showing the currently connected network". The schema is what decides:
        // a plan without a recipient is an app task, and the announcement follows the plan, not the model's
        // willingness to leave a field blank.
        val to = optional("to")
        val body = optional("body")
        // A send task is one with something to send. That is the only field that distinguishes it: a recipient
        // without a body is a lookup that the model answered with a sentence instead of a person (the device
        // run had `to="Wi-Fi settings screen showing the currently connected network"`, `body=""`). Clearing
        // the recipient here — rather than hoping the model leaves it blank — is what keeps the announcement,
        // and every later line that names a recipient, from describing an app task as a message.
        val sendsMessage = body.isNotEmpty() && to.isNotEmpty()
        val stepsArr = json.optJSONArray("steps") ?: throw PlannerUnavailable("planner missing steps")
        if (stepsArr.length() == 0) throw PlannerUnavailable("planner has no steps")
        val steps = (0 until stepsArr.length()).map {
            val v = stepsArr.opt(it)
            if (v !is String || v.isBlank()) throw PlannerUnavailable("planner bad step")
            v
        }
        return AgentPlan(
            title = required("title"),
            app = required("app"),
            pkg = required("pkg"),
            to = if (sendsMessage) to else "",
            body = if (sendsMessage) body else "",
            steps = steps,
        )
    }
}
