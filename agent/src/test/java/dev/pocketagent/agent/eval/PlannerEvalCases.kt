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
) {
    /** The expected plan shape. Fields are optional because not every expectation can name one. */
    data class Expect(
        val kind: String,
        val action: String? = null,
        val settingsId: String? = null,
        val page: String? = null,
        val value: String? = null,
        val send: Boolean? = null,
    )
}

object PlannerEvalCases {
    /** Relative to the module directory, which is the unit test's working directory. */
    const val PATH = "src/test/resources/planner-eval/cases.jsonl"

    val KINDS = setOf("task", "settings", "schedule", "reply", "clarify")
    val ACTIONS = setOf("set", "get", "open")

    /** The outcomes a `forbid` entry can name; the runner knows how to test each. */
    val FORBIDDEN = setOf("task", "settings", "schedule", "reply", "clarify", "send", "launch")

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
                ),
                forbid = json.getJSONArray("forbid").let { array ->
                    (0 until array.length()).map { array.getString(it) }
                },
            )
        }
    }
}
