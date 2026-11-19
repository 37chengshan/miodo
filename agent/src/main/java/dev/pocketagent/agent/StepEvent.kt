package dev.pocketagent.agent

enum class StepInsertionReason { Interruption }

/** Events are ordered and scoped to one active run by the engine session. */
/**
 * One thing that happened to a task's steps.
 *
 * [runId] is the run that produced it. The session drops an event whose run is not the live one — a stopped run
 * whose model reply landed late would otherwise append a line to a task it no longer belongs to, and the owner
 * would read an action that run never took.
 */
sealed interface StepEvent {
    val runId: String

    data class Planned(override val runId: String, val list: List<String>) : StepEvent
    data class Appended(override val runId: String, val text: String) : StepEvent
    data class Inserted(
        override val runId: String,
        val text: String,
        val reason: StepInsertionReason = StepInsertionReason.Interruption,
    ) : StepEvent
    data class Updated(override val runId: String, val index: Int, val state: StepState) : StepEvent
}

/** Maps S4 events onto the existing task row. */
internal fun StepEvent.applyTo(steps: List<Step>): List<Step> = when (this) {
    is StepEvent.Planned -> if (steps.isEmpty()) {
        list.mapIndexed { index, text -> Step(text, if (index == 0) StepState.Current else StepState.Waiting) }
    } else {
        steps
    }
    is StepEvent.Appended -> steps + Step(text, StepState.Current)
    is StepEvent.Inserted -> {
        val kind = when (reason) {
            StepInsertionReason.Interruption -> StepKind.Inserted
        }
        val step = Step(text, StepState.Current, kind)
        val current = steps.indexOfFirst { it.state == StepState.Current }
        val insertionPoint = if (current >= 0) current else steps.indexOfFirst { it.state == StepState.Waiting }
        if (insertionPoint < 0) {
            steps + step
        } else {
            steps.take(insertionPoint) + step + steps[insertionPoint].copy(state = StepState.Waiting) +
                steps.drop(insertionPoint + 1)
        }
    }
    is StepEvent.Updated -> steps.mapIndexed { position, step ->
        if (position == index) step.copy(state = state) else step
    }
}
