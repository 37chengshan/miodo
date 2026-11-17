package dev.pocketagent.agent

import android.content.Context
import android.content.SharedPreferences
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.Message
import dev.pocketagent.llm.Part
import dev.pocketagent.llm.okhttp.OkHttpChatClient
import org.json.JSONObject

/** LLM configuration is read from app-private prefs; never logged, never bundled. */
data class LlmConfig(val baseUrl: String, val apiKey: String, val model: String) {
    companion object {
        const val PREFS = "pocket_agent_llm"
        const val KEY_BASE_URL = "base_url"
        const val KEY_API_KEY = "api_key"
        const val KEY_MODEL = "model"
        fun fromPrefs(context: Context): LlmConfig? {
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val base = p.getString(KEY_BASE_URL, null) ?: return null
            val key = p.getString(KEY_API_KEY, null) ?: return null
            val model = p.getString(KEY_MODEL, null) ?: return null
            return LlmConfig(base, key, model)
        }
    }
}

/** OpenAI-compatible planner using the T4 OkHttp client. */
class LlmPlanner(context: Context, private val config: LlmConfig? = LlmConfig.fromPrefs(context)) : Planner {
    override fun plan(userText: String, context: PlanContext): AgentPlan {
        val cfg = config ?: throw PlannerUnavailable("LLM not configured")
        val client = OkHttpChatClient(cfg.baseUrl, cfg.apiKey)
        val request = ChatRequest(
            model = cfg.model,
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
        val text = turn.text ?: throw PlannerUnavailable("empty planner response")
        val json = JSONObject(text.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim())
        val steps = json.optJSONArray("steps")?.let { arr ->
            (0 until arr.length()).map { arr.getString(it) }
        } ?: emptyList()
        return AgentPlan(
            title = json.optString("title", "发送消息"),
            app = json.optString("app", context.defaultApp),
            pkg = json.optString("pkg", context.defaultPkg),
            to = json.optString("to", context.defaultTo),
            body = json.optString("body", userText),
            steps = if (steps.isEmpty()) listOf("定位目标", "填写正文", "等待审批", "发送") else steps,
        )
    }
}

/** Deterministic planner for tests / when the model is unavailable. */
class FixedPlanner(
    private val plan: AgentPlan = AgentPlan(
        "给测试收件人发消息", "M0 Inbox", "dev.pocketagent.m0target", "测试收件人",
        "你好，这是一条测试消息", listOf("打开 M0 Inbox", "填写正文", "等待审批", "发送"),
    ),
) : Planner {
    override fun plan(userText: String, context: PlanContext): AgentPlan = plan.copy(body = userText)
}
