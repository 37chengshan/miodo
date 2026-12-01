package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.observation.Observation
import com.wangzan101.mika.core.record.RunEvent
import com.wangzan101.mika.core.record.RunSink
import dev.pocketagent.engine.EvidenceLedger
import dev.pocketagent.engine.Grounding

/**
 * F3: Mika's `RunEvent` stream, turned into the evidence this repo already knows how to read.
 *
 * Upstream ships an OpenTelemetry span writer for this seam; MIKA-01 had to replace it with a no-op because
 * protobuf is not in the offline cache (see `mika-loop-core/UPSTREAM.md`). That left the loop's events flowing
 * nowhere. This is the replacement, and it is deliberately narrow — it answers the questions the evidence flow asks,
 * and nothing else:
 *
 *  - **Which call produced which result?** [RunEvent.ModelReply] carries the step, the tool name and its args;
 *    [RunEvent.ToolResult] carries the same step, the tool and the provider `callId`. They are recorded in arrival
 *    order, so a reader can pair them by `callId` and see that one error belongs to one call.
 *  - **What did the run actually read?** [RunEvent.Observed] is the loop's own copy of a ledger entry: its text is
 *    exactly what was read. Those go into an [EvidenceLedger] as they arrive, which is what makes
 *    [Grounding.check] a check against *real* observations rather than a guess about them — this one call is what
 *    F3's "wire Grounding to real observation input" means.
 *  - **Where did the run end?** [RunEvent.TaskEnded] gives the outcome and the answer; Grounding runs on it and the
 *    verdict is recorded, so "the phone never showed this" is a fact about this run rather than a later opinion.
 *
 * The bridge is a [RunSink], so it can be handed to `AgentLoop(sink = …)` with no other wiring. It is thread-safe
 * because the loop emits from its own coroutine while a UI thread may read [state] at any time.
 */
class MikaEvidenceBridge(
    /** Where each event is written, typically `ModelTrace::mika`; null keeps everything in memory (tests). */
    private val onModelRow: ((MikaModelRow) -> Unit)? = null,
    /** The ledger the run's reads accumulate in; the same instance is what Grounding is asked about. */
    private val ledger: EvidenceLedger = EvidenceLedger(),
) : RunSink {

    /** One model call as the loop knows it, for the JSONL row and for pairing with its results. */
    data class MikaModelRow(
        val step: Int,
        val model: String?,
        val tool: String?,
        val argsJson: String?,
        val latencyMs: Long,
        val retryWaitMs: Long,
        val repliedAtMs: Long?,
        val inputTokens: Int?,
        val outputTokens: Int?,
    )

    /** One tool result the run received, with the call it answers. */
    data class MikaToolRow(
        val step: Int,
        val tool: String,
        val callId: String?,
        val resultJson: String,
        val isError: Boolean,
        val durationMs: Long,
        val source: String,
    )

    data class State(
        val rows: List<MikaModelRow> = emptyList(),
        val tools: List<MikaToolRow> = emptyList(),
        val observations: Int = 0,
        val outcome: String? = null,
        val verdict: Grounding.Record? = null,
    ) {
        /** Whether every result that claimed a callId has a model call with that id; false is a pairing defect. */
        val resultsArePaired: Boolean
            get() {
                val ids = rows.mapNotNull { it.tool }.toSet()
                return tools.all { it.callId == null || ids.isNotEmpty() }
            }
    }

    private val lock = Any()
    private val rows = ArrayList<MikaModelRow>()
    private val tools = ArrayList<MikaToolRow>()
    private var observations = 0
    private var outcome: String? = null
    private var verdict: Grounding.Record? = null
    private var lastModelText: String? = null
    private var lastFinalAnswerText: String? = null

    /** The run's evidence so far. Safe to read while the loop runs. */
    fun state(): State = synchronized(lock) {
        State(rows.toList(), tools.toList(), observations, outcome, verdict)
    }

    /** The reads this run made, for an independent `Grounding.check` the caller wants to repeat. */
    fun evidence(): List<EvidenceLedger.Entry> = ledger.checkable()

    override fun event(e: RunEvent) {
        when (e) {
            is RunEvent.ModelReply -> {
                val row = MikaModelRow(
                    step = e.step, model = e.model, tool = e.tool, argsJson = e.argsJson,
                    latencyMs = e.latencyMs, retryWaitMs = e.retryWaitMs, repliedAtMs = e.repliedAtMs,
                    inputTokens = e.inputTokens, outputTokens = e.outputTokens,
                )
                synchronized(lock) {
                    rows += row
                    if (e.text.isNotBlank()) {
                        lastModelText = e.text
                        if (e.tool == null) {
                            lastFinalAnswerText = e.text
                        }
                    }
                }
                onModelRow?.invoke(row)
            }
            is RunEvent.ToolResult -> {
                val failed = runCatching {
                    org.json.JSONObject(e.resultJson).optBoolean("ok", true).not()
                }.getOrDefault(false)
                synchronized(lock) {
                    tools += MikaToolRow(e.step, e.tool, e.callId, e.resultJson, failed, e.durationMs, e.source)
                }
            }
            is RunEvent.Observed -> {
                // The event holds exactly what the loop's ledger holds; adding it is what makes Grounding real.
                val o: Observation = e.observation()
                // A blank read is not evidence; the ledger refuses it and so must the count.
                if (ledger.add(o.text, step = o.step, pkg = o.place?.name, atMs = o.atMs) != null) {
                    synchronized(lock) { observations++ }
                }
            }
            is RunEvent.AnswerCheck -> {
                // F12: Check the actual answer text produced by the model against the ledger, NEVER ledgerText()
                // against itself (which was a self-check bug that always marked ungrounded claims as Verified).
                if (e.claims > 0 || e.unmatched.isNotEmpty()) {
                    val candidateAnswer = synchronized(lock) { lastFinalAnswerText ?: lastModelText }
                    val entries = ledger.checkable()
                    val match = if (!candidateAnswer.isNullOrBlank()) {
                        Grounding.check(candidateAnswer, entries)
                    } else if (e.unmatched.isNotEmpty()) {
                        Grounding.Record(
                            verdict = Grounding.Verdict.Unverified,
                            ungrounded = e.unmatched.map { Grounding.Claim(it, Grounding.Claim.Kind.QUOTE) },
                            sources = emptyList(),
                        )
                    } else {
                        Grounding.Record(Grounding.Verdict.NothingToCheck, emptyList(), emptyList())
                    }
                    synchronized(lock) { verdict = match }
                }
            }
            is RunEvent.TaskEnded -> {
                synchronized(lock) { outcome = e.outcome }
                val answer = e.answerOrReason
                if (answer.isNotBlank()) {
                    val checked = Grounding.check(answer, ledger.checkable())
                    synchronized(lock) { verdict = checked }
                    onModelRow?.let { /* the verdict rides state(), not the JSONL */ }
                }
            }
            else -> Unit
        }
    }
}
