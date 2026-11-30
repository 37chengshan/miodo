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
    /** The next app of a multi-app task is in front: what was under way is done, and this is under way now. */
    data class Entered(override val runId: String, val text: String) : StepEvent
    data class Inserted(
        override val runId: String,
        /**
         * The line as the loop described it. Kept for the log and for a caller with no copy table; the screen
         * prefers [key] when one is given.
         */
        val text: String,
        val reason: StepInsertionReason = StepInsertionReason.Interruption,
        /**
         * The same line as a copy key and its argument, when the loop knows which one it means.
         *
         * The loop has no business holding user-facing sentences — that is what `NoHardCodedCopyTest` exists to
         * keep out — but a step it inserts is still shown on a task card in the owner's language. Naming the key
         * here and rendering it in the session is the only arrangement where both are true.
         */
        val key: TextKey? = null,
        val keyArg: String? = null,
    ) : StepEvent
    data class Updated(override val runId: String, val index: Int, val state: StepState) : StepEvent
}

/**
 * The event as the owner will read it: a line's copy key is resolved here, where the copy table is.
 *
 * Separate from the update that consumes it so the resolution can be tested on its own — the loop only knows
 * which key it means, and a step that reaches a Chinese card in English is exactly the failure this prevents.
 */
internal fun StepEvent.resolved(texts: Texts): StepEvent =
    if (this is StepEvent.Inserted && key != null) copy(text = texts.text(key, keyArg.orEmpty())) else this

/**
 * The row's visible steps while a plan-indexed run is at [index], in the shape the cards read.
 *
 * The floating capsule and the in-app strip both name "the last step that is not done" (`LiveOverlay`, `Chat`), so
 * the list must stop at the step under way: a plan whose later steps were left visible under a current one would name
 * the *last planned* step instead of the one running. 11-29 walk: the Mika loop published its plan to the card but
 * never wrote the row, so the overlay sat on 打开信息应用 for the whole run while the card moved on.
 */
internal fun List<String>.rowStepsAt(index: Int, state: StepState): List<Step> {
    if (isEmpty()) return emptyList()
    val at = index.coerceIn(0, size - 1)
    return take(at + 1).mapIndexed { i, text -> Step(text, if (i < at) StepState.Done else state) }
}

/**
 * [rowStepsAt] applied to an existing row, refusing to move backwards.
 *
 * The loop announces the new current step and *then* the earlier ones done, so a later `Done` for an earlier index
 * must not shrink the row back to that index; it is already shown as done by the row's own prefix. Without this rule
 * the capsule would flick back to step 0 for a frame on every advance.
 */
internal fun List<Step>.advanceTo(plan: List<String>, index: Int, state: StepState): List<Step> {
    val shown = indexOfLast { it.state != StepState.Done }
    return if (shown >= 0 && index < shown) this else plan.rowStepsAt(index, state)
}

/** Maps S4 events onto the existing task row. */
internal fun StepEvent.applyTo(steps: List<Step>): List<Step> = when (this) {
    is StepEvent.Planned -> if (steps.isEmpty()) {
        list.mapIndexed { index, text -> Step(text, if (index == 0) StepState.Current else StepState.Waiting) }
    } else {
        steps
    }
    // An appended step is a verified effect, so it is done the moment it arrives, and so is whatever was under way
    // before it (the launch, or the planned step the action carried out).
    // The planned steps still waiting were a guess made before the screen was read; once the loop acts, what it did
    // replaces them rather than sitting under them.
    is StepEvent.Appended -> steps.filter { it.state != StepState.Waiting }
        .map { if (it.state == StepState.Current) it.copy(state = StepState.Done) else it } +
        Step(text, StepState.Done)
    // Idempotent: a stage continued on another screen enters its own line again.
    is StepEvent.Entered -> if (steps.any { it.state == StepState.Current && it.text == text }) {
        steps
    } else {
        steps.filter { it.state != StepState.Waiting }
            .map { if (it.state == StepState.Current) it.copy(state = StepState.Done) else it } +
            Step(text, StepState.Current)
    }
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
