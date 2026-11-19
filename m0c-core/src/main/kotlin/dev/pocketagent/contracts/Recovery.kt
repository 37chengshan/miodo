package dev.pocketagent.contracts

/**
 * Every stage that can appear in the append-only journal. The wire names are the
 * coordinator's oracle vocabulary; [fromWire] is the only accepted mapping.
 */
enum class Stage(val wire: String) {
    INTENT("intent"),
    APPROVAL_REQUESTED("approval_requested"),
    /**
     * 完全放手: the engine approved this action itself instead of asking the owner.
     *
     * A distinct stage, not a flag on [APPROVAL_REQUESTED]: reading a journal afterwards must answer "was a
     * person involved" without inferring it from the absence of a capsule. It carries the same four facts the
     * capsule would have shown.
     */
    APPROVAL_AUTO("approval_auto"),
    AUTHORIZED("authorized"),
    DISPATCHED("dispatched"),
    COMPLETED("completed"),
    UNKNOWN("unknown"),
    REPORTED("reported"),
    DENIED("denied"),
    EXPIRED("expired"),
    STOPPED("stopped"),
    HANDOFF("handoff"),
    REJECTED("rejected"),
    NEEDS_RECONCILE("needs_reconcile"),
    ;

    companion object {
        fun fromWire(wire: String): Stage =
            entries.firstOrNull { it.wire == wire }
                ?: throw IllegalArgumentException("unknown journal stage: $wire")
    }
}

/**
 * One append-only journal line.
 *
 * [actionId] is null for task-level facts (for example a task-level handoff) and
 * set for anything that concerns one action. [detail] is a flat string map so the
 * JSONL encoding stays stable and forward-compatible.
 */
data class JournalEvent(
    val at: Long,
    val taskId: String,
    val actionId: String?,
    val stage: Stage,
    val detail: Map<String, String> = emptyMap(),
)

/** Whether recovery may resume by itself or needs the owner in the loop. */
enum class RecoveryDisposition {
    /** Safe to resume from the journal with owner-compatible steps. */
    RESUMABLE,

    /** Owner must decide; the engine will not act on its own. */
    NEEDS_OWNER,
}

/**
 * What recovery learned from the journal for one action: the furthest stage it
 * can prove, the results that definitely executed, and those executed but never
 * reported back.
 */
data class RecoveryRecord(
    val stage: Stage,
    val executed: List<ActionResult>,
    val unreported: List<ActionResult>,
    val disposition: RecoveryDisposition,
)
