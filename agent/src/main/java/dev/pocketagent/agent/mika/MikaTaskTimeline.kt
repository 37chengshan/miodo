package dev.pocketagent.agent.mika

import dev.pocketagent.agent.runui.RunResult
import dev.pocketagent.agent.runui.RunUiEvent
import dev.pocketagent.agent.runui.StepUiState
import dev.pocketagent.agent.runui.TaskRunLedger

/** Several Mika segments share one task card; only the session can finish the whole task. */
internal class MikaTaskTimeline(
    private val runId: String,
    private val title: String,
    private val app: String,
    private val plan: List<String>,
    private val rowId: Long,
    private val ledger: TaskRunLedger,
) {
    private var sequence = 0L
    private var segment = 0
    private var started = false
    private var ended = false

    @Synchronized
    fun segment(step: Int? = null): (RunUiEvent) -> Unit {
        val namespace = "segment-${++segment}:"
        return { event -> accept(event, step, namespace) }
    }

    @Synchronized
    private fun accept(event: RunUiEvent, step: Int?, namespace: String) {
        if (ended || event.runId != runId) return
        if (!started) {
            started = true
            ledger.publish(RunUiEvent.Started(runId, ++sequence, event.atMs, title, app, plan, rowId))
        }
        val seq = ++sequence
        val next = when (event) {
            is RunUiEvent.Started -> step?.let {
                RunUiEvent.Step(runId, seq, event.atMs, it, StepUiState.Current)
            }
            is RunUiEvent.Step -> if (step == null) event.copy(seq = seq) else null
            is RunUiEvent.Thought -> event.copy(seq = seq)
            is RunUiEvent.ToolCall -> event.copy(seq = seq, callId = namespace + event.callId)
            is RunUiEvent.Question -> event.copy(seq = seq)
            is RunUiEvent.Approval -> event.copy(seq = seq)
            is RunUiEvent.Held -> event.copy(seq = seq)
            is RunUiEvent.Ended -> if (step != null && event.result == RunResult.Done) {
                RunUiEvent.Step(runId, seq, event.atMs, step, StepUiState.Done)
            } else null
        }
        next?.let(ledger::publish)
    }

    @Synchronized
    fun finish(result: RunResult, atMs: Long, reason: String? = null, answer: String? = null) {
        if (ended) return
        ended = true
        if (started) ledger.publish(RunUiEvent.Ended(runId, ++sequence, atMs, result, reason, answer))
    }
}
