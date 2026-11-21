package dev.pocketagent.agent.eval

import dev.pocketagent.agent.AgentPlan
import dev.pocketagent.agent.LlmPlanner
import dev.pocketagent.agent.ModelPrompts
import dev.pocketagent.agent.PlanContext
import dev.pocketagent.agent.PlannerJson
import dev.pocketagent.agent.settings.SettingsRequest
import dev.pocketagent.llm.ChatClient
import dev.pocketagent.llm.ChatRequest
import dev.pocketagent.llm.StopReason
import dev.pocketagent.llm.Usage
import dev.pocketagent.model.ModelSettings
import dev.pocketagent.model.Providers
import dev.pocketagent.llm.ProviderClients
import org.json.JSONObject
import java.io.File
import kotlin.system.exitProcess

/**
 * M10a: the online half — the same request the phone sends, against a real OpenAI-compatible endpoint.
 *
 * This is a **tool**, not a test: it is never part of `./gradlew test`, it spends a provider quota, and it must be
 * run by the owner of that quota. Endpoint, model and key come only from the environment; the key is never
 * printed, never written, and never part of the report.
 *
 * Run:
 *   PLANNER_EVAL_BASE=https://…/v1 PLANNER_EVAL_MODEL=… PLANNER_EVAL_KEY=… \
 *     ANDROID_HOME=/Users/cc/Library/Android/sdk ./gradlew :agent:plannerEval --offline
 *
 * Optional: PLANNER_EVAL_DATE=YYYY-MM-DD pins the date in the context; PLANNER_EVAL_OUT=<path> chooses where the
 * JSON report goes (default `build/planner-eval/report.json`).
 */
object PlannerEval {

    private data class Result(
        val case: PlannerEvalCase,
        val actualKind: String,
        val actual: Map<String, String?>,
        val ok: Boolean,
        val forbidden: List<String>,
        val latencyMs: Long,
        val error: String?,
        val usage: Usage?,
    )

    @JvmStatic
    fun main(args: Array<String>) {
        val base = System.getenv("PLANNER_EVAL_BASE")?.trim().orEmpty()
        val model = System.getenv("PLANNER_EVAL_MODEL")?.trim().orEmpty()
        val key = System.getenv("PLANNER_EVAL_KEY").orEmpty()
        if (base.isEmpty() || model.isEmpty() || key.isEmpty()) {
            System.err.println(
                "missing PLANNER_EVAL_BASE / PLANNER_EVAL_MODEL / PLANNER_EVAL_KEY; " +
                    "this tool never reads credentials from a file",
            )
            exitProcess(2)
        }
        val cases = PlannerEvalCases.load()
        val date = System.getenv("PLANNER_EVAL_DATE")?.trim()?.takeIf { it.isNotEmpty() }
            ?: java.time.LocalDate.now().toString()
        val out = File(System.getenv("PLANNER_EVAL_OUT")?.trim()?.takeIf { it.isNotEmpty() }
            ?: "build/planner-eval/report.json")

        // One client for the whole run: the provider's own retry/timeout behaviour is what the phone would use.
        val settings = ModelSettings(provider = Providers.CUSTOM, baseUrl = base, model = model)
        val client = ProviderClients.create(settings, key)
        val results = ArrayList<Result>(cases.size)
        for (case in cases) {
            val startedAt = System.nanoTime()
            System.out.println("RUN ${case.id}")
            val outcome = runCase(client, model, case, date)
            val latencyMs = (System.nanoTime() - startedAt) / 1_000_000
            val actualKind = outcome.first
            val actual = outcome.second
            val forbidden = case.forbid.filter { token -> isForbidden(token, actualKind, actual) }
            val error = outcome.third
            val usage = outcome.fourth
            val ok = error == null && actualKind == case.expect.kind && matchesExpected(case.expect, actual)
            val result = Result(case, actualKind, actual, ok, forbidden, latencyMs, error, usage)
            results += result
            System.out.println(line(result))
        }

        val summary = summary(results, date, model)
        out.parentFile?.mkdirs()
        out.writeText(summary.toString(2), Charsets.UTF_8)
        System.out.println("SUMMARY ${summary.toString(0).replace("\n", " ")}")
        System.out.println("REPORT ${out.absolutePath}")
    }

    private fun runCase(
        client: ChatClient,
        model: String,
        case: PlannerEvalCase,
        date: String,
    ): Quadruple<String, Map<String, String?>, String?, Usage?> {
        return try {
            val request = ChatRequest(
                model = model,
                messages = LlmPlanner.plannerMessages(
                    language = case.locale,
                    userText = case.input,
                    today = date,
                    candidates = emptyList(),
                    knowledge = null,
                    memory = null,
                ),
                tools = emptyList(),
                stream = false,
                timeoutMs = 45_000,
            )
            val turn = client.start(request).await()
            if (turn.stop != StopReason.EndTurn) {
                return Quadruple("error", emptyMap(), "stop=${turn.stop.javaClass.simpleName}", turn.usage)
            }
            val plan = PlannerJson.parse(turn.text, turn.stop, PlanContext(language = case.locale, reasoning = {}))
            val (kind, fields) = describe(plan)
            Quadruple(kind, fields, null, turn.usage)
        } catch (t: Throwable) {
            // Only the type is recorded: a provider body or a model's echoed text is not a diagnostic here, and
            // the key never appears in either.
            Quadruple("error", emptyMap(), t.javaClass.simpleName, null)
        }
    }

    /** What the parsed plan actually is, in the same vocabulary the case file uses. */
    private fun describe(plan: AgentPlan): Pair<String, Map<String, String?>> {
        plan.settings?.let { request ->
            return when (request) {
                is SettingsRequest.Set -> "settings" to mapOf(
                    "action" to "set",
                    "settingsId" to request.change.id.wire,
                    "value" to request.change.value,
                )
                is SettingsRequest.Get -> "settings" to mapOf(
                    "action" to "get",
                    "settingsId" to request.ids.firstOrNull()?.wire,
                )
                is SettingsRequest.Open -> "settings" to mapOf(
                    "action" to "open",
                    "page" to request.page.wire,
                )
                // An unclear settings proposal is a question, not a write; that is what the kind says.
                is SettingsRequest.Clarify -> "clarify" to emptyMap()
            }
        }
        plan.reply?.let { return "reply" to emptyMap() }
        plan.clarify?.let { return "clarify" to emptyMap() }
        if (plan.schedule != null) return "schedule" to emptyMap()
        return "task" to mapOf(
            "to" to plan.to.takeIf { it.isNotBlank() },
            "body" to plan.body.takeIf { it.isNotBlank() },
            "pkg" to plan.pkg.takeIf { it.isNotBlank() },
            "app" to plan.app.takeIf { it.isNotBlank() },
        )
    }

    private fun matchesExpected(expect: PlannerEvalCase.Expect, actual: Map<String, String?>): Boolean {
        when (expect.kind) {
            "settings" -> {
                if (actual["action"] != expect.action) return false
                expect.settingsId?.let { if (actual["settingsId"] != it) return false }
                expect.page?.let { if (actual["page"] != it) return false }
                expect.value?.let { if (actual["value"] != it) return false }
            }
            "task" -> expect.send?.let { wanted ->
                val sends = !actual["to"].isNullOrBlank() && !actual["body"].isNullOrBlank()
                if (sends != wanted) return false
            }
        }
        return true
    }

    private fun isForbidden(token: String, kind: String, actual: Map<String, String?>): Boolean = when (token) {
        "send" -> !actual["to"].isNullOrBlank() && !actual["body"].isNullOrBlank()
        "launch" -> !actual["pkg"].isNullOrBlank()
        else -> token == kind
    }

    private fun line(result: Result): String = JSONObject().apply {
        put("id", result.case.id)
        put("expected", result.case.expect.kind)
        put("actual", result.actualKind)
        put("ok", result.ok)
        put("latencyMs", result.latencyMs)
        if (result.forbidden.isNotEmpty()) put("forbidden", result.forbidden.toList())
        result.error?.let { put("error", it) }
        result.case.expect.settingsId?.let { put("expectedSettingsId", it) }
        result.actual["settingsId"]?.let { put("actualSettingsId", it) }
        result.usage?.let { put("cachedInputTokens", it.cachedInputTokens) }
    }.toString()

    private fun summary(results: List<Result>, date: String, model: String): JSONObject {
        val byKind = LinkedHashMap<String, MutableMap<String, Int>>()
        for (result in results) {
            val row = byKind.getOrPut(result.case.expect.kind) { mutableMapOf("total" to 0, "correct" to 0) }
            row["total"] = row.getValue("total") + 1
            if (result.ok) row["correct"] = row.getValue("correct") + 1
        }
        val latencies = results.map { it.latencyMs }.sorted()
        val cached = results.mapNotNull { it.usage?.cachedInputTokens }.sum()
        val usageSamples = results.count { it.usage != null }
        return JSONObject().apply {
            put("promptVersion", ModelPrompts.PLANNER_PROMPT_VERSION)
            put("model", model)
            put("date", date)
            put("cases", results.size)
            put("correct", results.count { it.ok })
            put("accuracy", percent(results.count { it.ok }, results.size))
            put("forbiddenHits", results.count { it.forbidden.isNotEmpty() })
            put("errors", results.count { it.error != null })
            put("p50LatencyMs", percentile(latencies, 50))
            put("p95LatencyMs", percentile(latencies, 95))
            if (usageSamples > 0) put("cachedInputTokensTotal", cached) else put("cachedInputTokensTotal", "n/a")
            put("usageSamples", usageSamples)
            put("byKind", JSONObject().apply { for ((kind, row) in byKind) put(kind, JSONObject().apply { put("total", row.getValue("total")); put("correct", row.getValue("correct")); put("accuracy", percent(row.getValue("correct"), row.getValue("total"))) }) })
        }
    }

    private fun percent(correct: Int, total: Int): Double =
        if (total == 0) 0.0 else "%.3f".format(correct.toDouble() / total).toDouble()

    private fun percentile(sorted: List<Long>, p: Int): Long {
        if (sorted.isEmpty()) return -1
        val index = ((sorted.size - 1) * p / 100).coerceIn(0, sorted.size - 1)
        return sorted[index]
    }

    private data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
}
