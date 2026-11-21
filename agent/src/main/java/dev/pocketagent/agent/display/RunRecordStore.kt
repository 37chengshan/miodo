package dev.pocketagent.agent.display

import dev.pocketagent.engine.RunRecord
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * W3b: where run records live, and what the UI reads.
 *
 * Two jobs, and they are different enough to be stated separately:
 *
 *  - **persistence**: one file per session, through [RunRecord]'s own atomic writer, so a crash cannot leave half a
 *    record and a corrupt file is moved aside rather than deleted (those bytes are the only evidence of the bug).
 *  - **liveness**: [latest] is a [StateFlow] so a page can draw the most recent run without polling. It publishes
 *    the *summary* — steps, outcome, usage — and not the whole timeline: a page that wants detail asks for it by
 *    run id, which keeps the flow cheap to observe.
 *
 * Screenshots deliberately do not pass through here: frames belong to S2's channel, and a record full of PNGs is a
 * record nobody can read or bound.
 */
class RunRecordStore(private val dir: File, private val keep: Int = MAX_SESSIONS) {

    /** The newest finished run, for a page that just wants "what happened last". */
    private val mutableLatest = MutableStateFlow<RunRecord?>(null)
    val latest: StateFlow<RunRecord?> = mutableLatest.asStateFlow()

    fun save(runId: String, record: RunRecord): Boolean {
        val ok = RunRecord.save(dir, runId, record)
        if (ok) {
            mutableLatest.value = record
            prune()
        }
        return ok
    }

    /** The stored record for [runId], or null when it was never written (a run that never finished). */
    fun load(runId: String): RunRecord? = RunRecord.load(dir, runId)

    /** Every stored run id, newest first — what a timeline page lists. */
    fun sessions(): List<String> = RunRecord.sessions(dir)

    /**
     * Deletes the oldest records beyond [keep].
     *
     * A cap on sessions rather than on bytes: records are small and bounded already, and "the last fifty runs" is
     * something a person can reason about while "forty megabytes" is not.
     */
    private fun prune() {
        val all = RunRecord.sessions(dir)
        if (all.size <= keep) return
        all.drop(keep).forEach { id ->
            runCatching { File(dir, "$id.txt").delete() }
        }
    }

    companion object {
        /** How many runs are kept. Enough to see a pattern, few enough that nobody wonders where the space went. */
        const val MAX_SESSIONS = 50
    }
}
