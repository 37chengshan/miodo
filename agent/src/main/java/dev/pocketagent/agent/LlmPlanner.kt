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
         * The planner's instructions. The language sentence is explicit because "think in the same
         * language as the user" alone did not work (measured 2026-11-18: reasoning stayed English).
         */
        /**
         * The language the reasoning is written in, from the device's first locale. The app ships two
         * resource sets (`values` = Chinese, `values-en` = English), so every other locale renders the
         * Chinese default: asking for English reasoning there would contradict what the user reads.
         */
        fun reasoningLanguage(locale: String): String = if (locale.startsWith("en")) "en" else "zh"

        fun plannerSystemPrompt(language: String): String {
            val chinese = language.startsWith("zh")
            val reasoningLanguage = if (chinese) {
                "Write all of your reasoning in Simplified Chinese (简体中文), because the user reads it."
            } else {
                "Write all of your reasoning in English, because the user reads it."
            }
            val apps = if (chinese) {
                "你只能规划这些 App 里的任务：M0 Inbox（包名 dev.pocketagent.m0target，收件人「测试收件人」）。" +
                    "用户要的是别的 App 时，pkg 照实填用户说的那个（不要改写成 M0 Inbox）。"
            } else {
                "You can only plan tasks in these apps: M0 Inbox (package dev.pocketagent.m0target, recipient \"测试收件人\")." +
                    " If the user asks for another app, put that app's real package in pkg (do not pretend it is M0 Inbox)."
            }
            return "You plan one Android task. Reply with one JSON object only: " +
                "{\"title\":string,\"app\":string,\"pkg\":string,\"to\":string,\"body\":string,\"steps\":[string]}\n" +
                reasoningLanguage + "\n" + apps
        }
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
                Message.System(plannerSystemPrompt(context.language)),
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
