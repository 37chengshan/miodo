package dev.pocketagent.agent

import android.content.Context
import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.ProviderClients
import dev.pocketagent.llm.StopReason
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
        val request = ChatRequest(
            model = settings.model,
            messages = listOf(
                Message.System(
                    "You plan one Android task. Reply with one JSON object only: " +
                        "{\"title\":string,\"app\":string,\"pkg\":string,\"to\":string,\"body\":string,\"steps\":[string]}",
                ),
                Message.User(listOf(Part.Text(userText))),
            ),
            tools = emptyList(),
            stream = false,
            timeoutMs = 20_000,
        )
        val turn = client.start(request).await()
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
        val body = required("body")
        val to = required("to")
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
            to = to,
            body = body,
            steps = steps,
        )
    }
}
