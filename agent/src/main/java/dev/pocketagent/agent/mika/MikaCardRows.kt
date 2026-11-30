package dev.pocketagent.agent.mika

import dev.pocketagent.agent.Row
import dev.pocketagent.agent.Step
import dev.pocketagent.agent.StepState
import dev.pocketagent.agent.runui.StepUiState

/**
 * U6 (11-29 walk): the card the owner reads while a Mika run works is the ledger's, which lives in memory; the
 * conversation row is what history saves. The row was written once at plan time — the plan's first step, current —
 * and never moved, so restarting the app rebuilt a finished 3-step task as one step: the card drew the plan from
 * the ledger while it was live and from the row after a restart (the walk saw three steps come back as one).
 *
 * This is the one fold that keeps the row's steps the same list the card shows: each step event the loop publishes
 * writes its state (and the plan's own words) into the task row, so the saved conversation is the card the owner
 * had. It is deliberately the plan *index*, like the card: a tool call is not a step.
 *
 * Pure and separate from the session because this is the fact history keeps; [MikaCardRowsTest] pins it together
 * with the history round trip that reproduces the walk.
 */
internal object MikaCardRows {

    /**
     * Folds one card step into the task row [taskRowId]: the plan's words for every index up to [index], the event's
     * state at [index], and everything already reached before it marked done (the loop is past those).
     *
     * A [StepUiState.Pending] event is the plan being laid out, not progress: the row is left as it is, so a run
     * that never advances keeps the one step it was created with. An index outside the plan is the producer's bug
     * (the card drops it too) and leaves the rows alone.
     */
    fun step(rows: List<Row>, taskRowId: Long, index: Int, state: StepUiState): List<Row> {
        if (state == StepUiState.Pending || index < 0) return rows
        val row = rows.lastOrNull { it is Row.Task && it.id == taskRowId } as? Row.Task ?: return rows
        val plan = planOf(row)
        if (index >= plan.size) return rows
        val mapped = when (state) {
            StepUiState.Current -> StepState.Current
            StepUiState.Done -> StepState.Done
            StepUiState.Failed -> StepState.Failed
            StepUiState.Pending -> return rows
        }
        val size = maxOf(row.steps.size, index + 1)
        val steps = ArrayList<Step>(size)
        for (i in 0 until size) {
            val existing = row.steps.getOrNull(i)
            val next = when {
                i < index -> StepState.Done
                i == index -> mapped
                else -> existing?.state ?: StepState.Current
            }
            steps += existing?.copy(state = next) ?: Step(plan[i], next)
        }
        // A plan step the run has not reached stays a step to come, never a second copy under the real actions
        // (`applyStep`'s rule for the old loop). Once the card has taken steps, the row shows those only.
        val upcoming = plan.drop(steps.size)
        return rows.map { if (it is Row.Task && it.id == taskRowId) it.copy(steps = steps, upcoming = upcoming) else it }
    }

    /** The plan the row was created with; an old saved row has none, so its own steps' words are the plan. */
    private fun planOf(row: Row.Task): List<String> =
        row.planSteps.ifEmpty { row.steps.map { it.text } + row.upcoming }
}
