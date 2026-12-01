/*
 * The release diagnostic export: one sanitized run summary the app writes itself, without run-as.
 *
 * The debug trace (ModelTrace) is app-private and unavailable in release by design; a daily run must still be
 * diagnosable. This exporter is the release channel: the main's adapter supplies the run's facts (the engine's
 * state/timings, the usage book, the approval journal), and this file writes the contract of
 * loop/f7/run-summary.py to the app's external files directory, where the runner can pull it without shell access.
 *
 * It is a *summary*, not a transcript: turns carry ids/names/durations, errors carry categories and redacted
 * messages, and the user's task text is absent unless the caller asks for content.
 */
package dev.pocketagent.agent.usage

import android.content.Context
import android.os.Build
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import org.json.JSONArray
import org.json.JSONObject

/** Who the app is, filled once per export. The runner's manifest adds the APK SHA, ROM and zone. */
data class AppFacts(
    val packageName: String,
    val versionName: String?,
    val versionCode: Long,
    val device: String,
    val manufacturer: String,
    val api: Int,
)

/** One turn the model took (planner or screen). */
data class TurnDiagnostic(
    val turn: Int,
    val phase: String,
    val model: String,
    val firstTokenMs: Long?,
    val durationMs: Long,
    val toolCalls: List<ToolCallDiagnostic> = emptyList(),
)

/** One tool call as the dispatcher reported it; [status] is the dispatcher's own word, not a guess. */
data class ToolCallDiagnostic(val name: String, val status: String)

/** One device-facing action and the state the engine recorded (NotSubmitted/Dispatched/NoEffect/Verified/Unknown). */
data class ActionDiagnostic(
    val actionId: String,
    val kind: String,
    val state: String,
    val durationMs: Long? = null,
)

/** One owner-card answer; [origin] is where the decision came from (test hook, owner, none). */
data class ApprovalDiagnostic(
    val actionId: String,
    val isSend: Boolean,
    val result: String,
    val origin: String,
)

/** The run's spend. [callsWithoutUsage] is calls whose provider reported no token block: counted, never zeroed. */
data class UsageDiagnostic(
    val inputTokens: Int,
    val outputTokens: Int,
    val cachedInputTokens: Int,
    val reasoningTokens: Int,
    val calls: Int,
    val callsWithoutUsage: Int,
)

/** One failed turn/phase, with a redacted message. */
data class ErrorDiagnostic(
    val phase: String,
    val category: String,
    val atMs: Long? = null,
    val message: String? = null,
)

/** What the app itself holds for this run. The runner's own files are added to the merged summary. */
data class EvidenceDiagnostic(
    val modelTrace: Boolean = false,
    val observeTrace: Boolean = false,
    val journal: Boolean = false,
    val export: Boolean = true,
    val screenFrames: Int = 0,
)

/** One run's sanitized facts; the main's adapter builds it from EngineSession/usage/journal. */
data class RunDiagnostic(
    val runId: String,
    val engine: String,
    val startedAtUtc: String,
    val endedAtUtc: String,
    val wallMs: Long,
    val firstTokenMs: Long?,
    val finalState: String,
    val endReason: String? = null,
    val startFailure: String? = null,
    val turns: List<TurnDiagnostic> = emptyList(),
    val actions: List<ActionDiagnostic> = emptyList(),
    val approvals: List<ApprovalDiagnostic> = emptyList(),
    val usage: UsageDiagnostic? = null,
    val errors: List<ErrorDiagnostic> = emptyList(),
    val evidence: EvidenceDiagnostic = EvidenceDiagnostic(),
    /** Present only when the adapter set it; written only with [DiagnosticExport.buildExport]'s includeContent. */
    val taskText: String? = null,
    /** F11: stage-by-stage timing breakdown (ms) for Mika single-entry diagnostics. */
    val llmTotalMs: Long? = null,
    val actionWaitTotalMs: Long? = null,
    val stageTimings: Map<String, Long> = emptyMap(),
)

/**
 * The single wiring point the main needs: read the latest run's facts for the exporter.
 *
 * The implementation lives where the run's truth lives (EngineSession for the state/timings, UsageBook for the
 * spend, the m0c-core journal for the approvals); this interface is all this file needs, so the exporter can be
 * tested without Android and wired in one place.
 */
interface DiagnosticSource {
    fun latestRun(): RunDiagnostic?
}

/** The release diagnostic export's contract (`miodo.run-summary/1`). */
object DiagnosticExport {
    const val SCHEMA = "miodo.run-summary/1"
    private const val DIR = "diagnostics"
    private val utc = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC)

    /** The app's own facts; [exportedAtUtc] is separate so a test can pin the clock. */
    fun appFacts(context: Context): AppFacts {
        val info = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0)
        }.getOrNull()
        val version = info?.let { if (Build.VERSION.SDK_INT >= 28) it.longVersionCode else @Suppress("DEPRECATION") it.versionCode.toLong() }
        return AppFacts(
            packageName = context.packageName,
            versionName = info?.versionName,
            versionCode = version ?: 0L,
            device = Build.MODEL.orEmpty(),
            manufacturer = Build.MANUFACTURER.orEmpty(),
            api = Build.VERSION.SDK_INT,
        )
    }

    fun exportedAtUtc(): String = utc.format(Instant.now())

    /**
     * The export document. Pure on purpose: the test builds one with fixed facts and checks the field names the
     * Python protocol (`loop/f7/run-summary.py`) validates, so the two sides cannot drift silently.
     */
    fun buildExport(
        facts: AppFacts,
        run: RunDiagnostic,
        includeContent: Boolean = false,
        exportedAtUtc: String = exportedAtUtc(),
    ): JSONObject = JSONObject().apply {
        put("schema", SCHEMA)
        put("exportedAtUtc", exportedAtUtc)
        put("app", JSONObject().apply {
            put("package", facts.packageName)
            put("versionName", facts.versionName ?: JSONObject.NULL)
            put("versionCode", facts.versionCode)
            put("device", facts.device)
            put("manufacturer", facts.manufacturer)
            put("api", facts.api)
        })
        put("run", JSONObject().apply {
            put("runId", scrub(run.runId))
            put("engine", scrub(run.engine))
            put("startedAtUtc", run.startedAtUtc)
            put("endedAtUtc", run.endedAtUtc)
            put("wallMs", run.wallMs)
            put("firstTokenMs", run.firstTokenMs ?: JSONObject.NULL)
            put("finalState", run.finalState)
            put("endReason", run.endReason?.let(::scrub) ?: JSONObject.NULL)
            put("startFailure", run.startFailure?.let(::scrub) ?: JSONObject.NULL)
            if (includeContent) {
                put("taskText", run.taskText?.let(::scrub) ?: JSONObject.NULL)
            }
            put("turns", JSONArray(run.turns.map { turn ->
                JSONObject().apply {
                    put("turn", turn.turn)
                    put("phase", turn.phase)
                    put("model", scrub(turn.model))
                    put("firstTokenMs", turn.firstTokenMs ?: JSONObject.NULL)
                    put("durationMs", turn.durationMs)
                    put("toolCalls", JSONArray(turn.toolCalls.map { call ->
                        JSONObject().put("name", scrub(call.name)).put("status", scrub(call.status))
                    }))
                }
            }))
            put("actions", JSONArray(run.actions.map { action ->
                JSONObject().apply {
                    put("actionId", scrub(action.actionId))
                    put("kind", scrub(action.kind))
                    put("state", scrub(action.state))
                    put("durationMs", action.durationMs ?: JSONObject.NULL)
                }
            }))
            put("approvals", JSONArray(run.approvals.map { approval ->
                JSONObject().apply {
                    put("actionId", scrub(approval.actionId))
                    put("isSend", approval.isSend)
                    put("result", scrub(approval.result))
                    put("origin", scrub(approval.origin))
                }
            }))
            put("usage", run.usage?.let { usage ->
                JSONObject().apply {
                    put("inputTokens", usage.inputTokens)
                    put("outputTokens", usage.outputTokens)
                    put("cachedInputTokens", usage.cachedInputTokens)
                    put("reasoningTokens", usage.reasoningTokens)
                    put("calls", usage.calls)
                    put("callsWithoutUsage", usage.callsWithoutUsage)
                }
            } ?: JSONObject.NULL)
            put("errors", JSONArray(run.errors.map { error ->
                JSONObject().apply {
                    put("phase", scrub(error.phase))
                    put("category", scrub(error.category))
                    put("atMs", error.atMs ?: JSONObject.NULL)
                    put("message", error.message?.let(::scrub) ?: JSONObject.NULL)
                }
            }))
            put("evidence", JSONObject().apply {
                put("modelTrace", run.evidence.modelTrace)
                put("observeTrace", run.evidence.observeTrace)
                put("journal", run.evidence.journal)
                put("export", run.evidence.export)
                put("screenFrames", run.evidence.screenFrames)
            })
            run.llmTotalMs?.let { put("llmTotalMs", it) }
            run.actionWaitTotalMs?.let { put("actionWaitTotalMs", it) }
            if (run.stageTimings.isNotEmpty()) {
                put("stageTimings", JSONObject().apply {
                    run.stageTimings.forEach { (k, v) -> put(scrub(k), v) }
                })
            }
        })
    }

    /**
     * Writes the export under the app's external files directory (`diagnostics/`), where `adb pull` reaches it
     * without run-as — the release channel. Returns the file, or null when the device has no external storage.
     */
    // Run-end IO and the owner's share can arrive in the same second and use the same tmp/target pair.
    // Serialize the pair so a loser cannot remove the winner's file after its tmp has already been renamed.
    @Synchronized
    fun write(context: Context, run: RunDiagnostic, includeContent: Boolean = false): File? {
        val dir = context.getExternalFilesDir(null)?.resolve(DIR) ?: return null
        if (!dir.isDirectory && !dir.mkdirs()) return null
        val json = buildExport(appFacts(context), run, includeContent)
        val stamp = utc.format(Instant.now()).replace(":", "").replace("-", "")
        val target = File(dir, "summary-${run.runId}-$stamp.json")
        val tmp = File(dir, "${target.name}.tmp")
        tmp.writeText(json.toString())
        // A second export of the same run inside the same second — the run-end write and an owner's copy right
        // after it — must replace the first, not fail its own rename because the target is already there.
        if (!tmp.renameTo(target)) {
            target.delete()
            if (!tmp.renameTo(target)) {
                tmp.delete()
                return null
            }
        }
        return target
    }

    /**
     * B4 (11-29 walk): the newest finished summary on disk. Every run writes one at its end; the in-memory copy is
     * gone once the process is, and that is exactly when the owner reaches for About → 导出问题日志.
     */
    fun newest(context: Context): File? =
        context.getExternalFilesDir(null)?.resolve(DIR)
            ?.listFiles { f -> f.isFile && f.name.startsWith("summary-") && f.name.endsWith(".json") }
            ?.maxByOrNull { it.lastModified() }

    // The same redaction the debug trace applies: keys, bearer tokens, image data and query strings never enter
    // the export, even in an error message copied from an HTTP client.
    private fun scrub(raw: String): String {
        var value = raw
        value = urlWithQuery.replace(value) { it.value.substringBefore('?') }
        value = dataImage.replace(value, "[image]")
        value = credentialField.replace(value) { it.groupValues[1] + "[redacted]" }
        value = bearer.replace(value, "Bearer [redacted]")
        return apiToken.replace(value, "[redacted]")
    }

    private val urlWithQuery = Regex("""https?://[^\s"<>?]+\?[^\s"<>]*""", RegexOption.IGNORE_CASE)
    private val dataImage = Regex("""data:image/[^;,\s]+;base64,[A-Za-z0-9+/=]+""", RegexOption.IGNORE_CASE)
    private val credentialField =
        Regex("""(?i)((?:authorization|(?:api[-_ ]?)?key|access[_-]?token|password|secret)["']?\s*[:=]\s*["']?)(?:bearer\s+)?[^"';,}\s]+""")
    private val bearer = Regex("""\bBearer\s+[^"\s,]+""", RegexOption.IGNORE_CASE)
    private val apiToken = Regex("""\b(?:sk|ghp|github_pat|xoxb|xoxp)[-_][A-Za-z0-9_-]{8,}""")
}
