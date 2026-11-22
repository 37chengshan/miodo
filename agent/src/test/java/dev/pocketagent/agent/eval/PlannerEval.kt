package dev.pocketagent.agent.eval

import dev.pocketagent.agent.LlmPlanner
import dev.pocketagent.agent.ModelPrompts
import dev.pocketagent.agent.PlanContext
import dev.pocketagent.agent.PlannerJson
import dev.pocketagent.agent.PlannerUnavailable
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
 * Optional: PLANNER_EVAL_NOW=<ISO offset date-time> pins the default clock in the context (a case may pin its
 * own `now`); PLANNER_EVAL_OUT=<path> chooses where the JSON report goes (default
 * `build/planner-eval/report.json`).
 */
object PlannerEval {

    private data class Result(
        val case: PlannerEvalCase,
        val actual: ObservedPlan,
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
        // M10b: the clock a case does not pin. PLANNER_EVAL_NOW keeps a whole run on one synthetic minute, which
        // is what makes a relative-time case repeatable; without it the real clock is used.
        val defaultNow = System.getenv("PLANNER_EVAL_NOW")?.trim()?.takeIf { it.isNotEmpty() }
            ?: java.time.OffsetDateTime.now().toString()
        val out = File(System.getenv("PLANNER_EVAL_OUT")?.trim()?.takeIf { it.isNotEmpty() }
            ?: "build/planner-eval/report.json")

        // One client for the whole run: the provider's own retry/timeout behaviour is what the phone would use.
        val settings = ModelSettings(provider = Providers.CUSTOM, baseUrl = base, model = model)
        val client = ProviderClients.create(settings, dev.pocketagent.secrets.PlannerCredential(key))
        val results = ArrayList<Result>(cases.size)
        var retries = 0
        for (case in cases) {
            val startedAt = System.nanoTime()
            System.out.println("RUN ${case.id}")
            var outcome = runCase(client, model, case, defaultNow)
            // M10c: one retry when this attempt itself reports PlannerUnavailable — a one-off failure, not a
            // stable answer the prompt is responsible for. Production has no such retry.
            if (outcome.second == PlannerUnavailable::class.java.simpleName) {
                retries++
                System.out.println("RETRY ${case.id} reason=${outcome.second}")
                outcome = runCase(client, model, case, defaultNow)
            }
            val latencyMs = (System.nanoTime() - startedAt) / 1_000_000
            val observed = outcome.first
            val forbidden = case.forbid.filter { token -> PlannerEvalJudge.forbidden(token, observed) }
            val error = outcome.second
            val usage = outcome.third
            val ok = error == null && PlannerEvalJudge.matches(case.expect, observed)
            val result = Result(case, observed, ok, forbidden, latencyMs, error, usage)
            results += result
            System.out.println(line(result))
        }

        val summary = summary(results, defaultNow, model, retries)
        out.parentFile?.mkdirs()
        out.writeText(summary.toString(2), Charsets.UTF_8)
        System.out.println("SUMMARY ${summary.toString(0).replace("\n", " ")}")
        System.out.println("REPORT ${out.absolutePath}")
    }

    private fun runCase(
        client: ChatClient,
        model: String,
        case: PlannerEvalCase,
        defaultNow: String,
    ): Triple<ObservedPlan, String?, Usage?> {
        return try {
            val request = ChatRequest(
                model = model,
                messages = LlmPlanner.plannerMessages(
                    language = case.locale,
                    userText = case.input,
                    now = case.now ?: defaultNow,
                    agentName = case.agentName,
                    ownerName = case.ownerName,
                    candidates = case.candidates.map { "${it.label} = ${it.pkg}" },
                    knowledge = null,
                    memory = null,
                ),
                tools = emptyList(),
                stream = false,
                timeoutMs = 45_000,
            )
            val turn = client.start(request).await()
            if (turn.stop != StopReason.EndTurn) {
                return Triple(ObservedPlan("error"), "stop=${turn.stop.javaClass.simpleName}", turn.usage)
            }
            val plan = PlannerJson.parse(turn.text, turn.stop, PlanContext(language = case.locale, reasoning = {}))
            Triple(describe(plan), null, turn.usage)
        } catch (t: Throwable) {
            // Only the type is recorded: a provider body or a model's echoed text is not a diagnostic here, and
            // the key never appears in either.
            Triple(ObservedPlan("error"), t.javaClass.simpleName, null)
        }
    }

    /** What the parsed plan actually is, in the case file's vocabulary. */
    private fun describe(plan: dev.pocketagent.agent.AgentPlan): ObservedPlan {
        plan.settings?.let { request ->
            return when (request) {
                is SettingsRequest.Set -> ObservedPlan(
                    kind = "settings",
                    settingsAction = "set",
                    settingsId = request.change.id.wire,
                    settingsValue = request.change.value,
                )
                is SettingsRequest.Get -> ObservedPlan(
                    kind = "settings",
                    settingsAction = "get",
                    settingsId = request.ids.firstOrNull()?.wire,
                )
                is SettingsRequest.Open -> ObservedPlan(
                    kind = "settings",
                    settingsAction = "open",
                    settingsPage = request.page.wire,
                )
                // An unclear settings proposal is a question, not a write; that is what the kind says.
                is SettingsRequest.Clarify -> ObservedPlan("clarify")
            }
        }
        plan.reply?.let { return ObservedPlan("reply") }
        plan.clarify?.let { return ObservedPlan("clarify") }
        plan.schedule?.let { schedule ->
            return ObservedPlan(
                kind = "schedule",
                scheduleAt = schedule.timing.at,
                scheduleRepeatAt = schedule.timing.repeatAt,
            )
        }
        return ObservedPlan(
            kind = "task",
            sends = plan.sendsMessage,
            pkg = plan.pkg.takeIf { it.isNotBlank() },
        )
    }

    private fun line(result: Result): String = JSONObject().apply {
        put("id", result.case.id)
        put("expected", result.case.expect.kind)
        put("actual", result.actual.kind)
        put("ok", result.ok)
        put("latencyMs", result.latencyMs)
        if (result.forbidden.isNotEmpty()) put("forbidden", result.forbidden.toList())
        result.error?.let { put("error", it) }
        if (result.actual.kind == "settings") {
            put("actualSettings", JSONObject().apply {
                result.actual.settingsAction?.let { put("action", it) }
                result.actual.settingsId?.let { put("id", it) }
                result.actual.settingsPage?.let { put("page", it) }
                // The value is the model's answer, not the owner's data: a name it was told to set. Recording it
                // is what tells "set the right id to the wrong value" from "set the wrong id".
                result.actual.settingsValue?.let { put("value", it) }
            })
        }
        if (result.actual.kind == "schedule") {
            put("actualSchedule", JSONObject().apply {
                result.actual.scheduleAt?.let { put("at", it) }
                result.actual.scheduleRepeatAt?.let { put("repeatAt", it) }
            })
        }
        result.case.expect.settingsId?.let { put("expectedSettingsId", it) }
        result.case.expect.at?.let { put("expectedAt", it) }
        result.usage?.let { put("cachedInputTokens", it.cachedInputTokens) }
    }.toString()

    private fun summary(results: List<Result>, defaultNow: String, model: String, retries: Int): JSONObject {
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
            put("defaultNow", defaultNow)
            put("cases", results.size)
            put("correct", results.count { it.ok })
            put("accuracy", percent(results.count { it.ok }, results.size))
            put("forbiddenHits", results.count { it.forbidden.isNotEmpty() })
            put("errors", results.count { it.error != null })
            put("retries", retries)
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

}
