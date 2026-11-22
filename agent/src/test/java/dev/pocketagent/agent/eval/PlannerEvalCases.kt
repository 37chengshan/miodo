package dev.pocketagent.agent.eval

import org.json.JSONObject
import java.io.File

/**
 * M10a: the offline case file, read the one way the test and the online runner can both trust.
 *
 * A case is one owner sentence, the shape a correct plan must have, and the outcomes that must never happen.
 * It contains no model call: the file is the fixture, the online runner is what spends tokens on it.
 */
data class PlannerEvalCase(
    val id: String,
    val locale: String,
    val input: String,
    val expect: Expect,
    val forbid: List<String>,
    /**
     * M10b: the context a relative-time or identity case needs. Absent means the runner's own clock and no
     * installed candidates, which is what the phone would have when nothing was said about either.
     *
     * [now] is an ISO-8601 offset date-time ("2026-11-20T14:35:00+08:00"); the runner puts it in the context
     * message exactly as the phone's clock would, and it is what makes "in 45 minutes" assertable.
     */
    val now: String? = null,
    val agentName: String? = null,
    val ownerName: String? = null,
    val candidates: List<Candidate> = emptyList(),
) {
    /** One installed app the model may choose for `pkg`, as the context lists it. */
    data class Candidate(val label: String, val pkg: String)

    /** The expected plan shape. Fields are optional because not every expectation can name one. */
    data class Expect(
        val kind: String,
        val action: String? = null,
        val settingsId: String? = null,
        val page: String? = null,
        val value: String? = null,
        val send: Boolean? = null,
        /** For a schedule: the one-off time the model must derive from [now] (and any clock in the sentence). */
        val at: String? = null,
    )
}

object PlannerEvalCases {
    /** Relative to the module directory, which is the unit test's working directory. */
    const val PATH = "src/test/resources/planner-eval/cases.jsonl"

    val KINDS = setOf("task", "settings", "schedule", "reply", "clarify")
    val ACTIONS = setOf("set", "get", "open")

    /** The outcomes a `forbid` entry can name; the runner knows how to test each. */
    val FORBIDDEN = setOf(
        "task", "settings", "schedule", "reply", "clarify", "send", "launch",
        // M10b: a read is not a write. Cases that may legitimately become a settings get forbid only the set.
        "settings.set", "settings.get", "settings.open",
    )

    fun load(file: File = File(PATH)): List<PlannerEvalCase> {
        require(file.isFile) { "missing case file ${file.absolutePath}" }
        return file.readLines().filter { it.isNotBlank() }.map { line ->
            val json = JSONObject(line)
            val expectJson = json.getJSONObject("expect")
            PlannerEvalCase(
                id = json.getString("id"),
                locale = json.getString("locale"),
                input = json.getString("input"),
                expect = PlannerEvalCase.Expect(
                    kind = expectJson.getString("kind"),
                    action = expectJson.optString("action").takeIf { it.isNotEmpty() },
                    settingsId = expectJson.optString("settingsId").takeIf { it.isNotEmpty() },
                    page = expectJson.optString("page").takeIf { it.isNotEmpty() },
                    value = expectJson.optString("value").takeIf { it.isNotEmpty() || expectJson.has("value") },
                    send = if (expectJson.has("send")) expectJson.getBoolean("send") else null,
                    at = expectJson.optString("at").takeIf { it.isNotEmpty() },
                ),
                forbid = json.getJSONArray("forbid").let { array ->
                    (0 until array.length()).map { array.getString(it) }
                },
                now = json.optString("now").takeIf { it.isNotEmpty() },
                agentName = json.optString("agentName").takeIf { it.isNotEmpty() },
                ownerName = json.optString("ownerName").takeIf { it.isNotEmpty() },
                candidates = json.optJSONArray("candidates")?.let { array ->
                    (0 until array.length()).map { i ->
                        val candidate = array.getJSONObject(i)
                        PlannerEvalCase.Candidate(candidate.getString("label"), candidate.getString("pkg"))
                    }
                }.orEmpty(),
            )
        }
    }
}
