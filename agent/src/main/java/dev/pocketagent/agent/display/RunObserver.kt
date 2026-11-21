package dev.pocketagent.agent.display

import dev.pocketagent.engine.EvidenceLedger
import dev.pocketagent.engine.Grounding
import dev.pocketagent.engine.RunRecord

/**
 * W3a + W3b, attached to a run as an observer rather than built into the loop.
 *
 * Two questions are answered here, and both are about the run *after* it happened:
 *
 *  - **Can the answer be trusted?** Every screen the loop read goes into an [EvidenceLedger]; when the model says
 *    it is done, [Grounding] checks the answer's checkable claims against those screens. Nothing is sent to a
 *    second model: `Unverified` means "the phone never showed this", and saying so plainly is more useful than
 *    asking another model to argue about it.
 *  - **What did the run do and cost?** Each step goes into a [RunRecord] with its action, effect and duration.
 *
 * Deliberately an observer: the loop decides what to do next, and none of that changes because someone is
 * interested in the answer. That also keeps this out of the file two other changes are touching.
 */
class RunObserver(
    /** Where a finished run's record is written; null keeps it in memory (previews, tests). */
    private val store: RunRecordStore? = null,
    private val runId: String = "",
    private val record: RunRecord = RunRecord(),
    private val ledger: EvidenceLedger = EvidenceLedger(),
    /** Called with the verdict once the answer is in, so the UI can mark it. */
    private val onVerdict: (Grounding.Record) -> Unit = {},
) : LoopObserver {

    /** The verdict for the finished run, or null while it is still running. */
    @Volatile
    var verdict: Grounding.Record? = null
        private set

    /** The timeline, for a page that shows what the run did. */
    fun timeline(): List<RunRecord.Step> = record.timeline()
    fun usage(): RunRecord.Usage = record.usage()

    override fun onObserved(step: Int, pkg: String?, text: String) {
        // The ledger is what a claim is later checked against, so it is fed even when the answer never comes: a
        // stopped run's summary cites the same screens.
        ledger.add(text, step = step, pkg = pkg)
        record.step(index = step, action = "observe", target = pkg)
    }

    override fun onDone(answer: String) {
        val checked = Grounding.check(answer, ledger.checkable())
        verdict = checked
        // Keyed by the verdict so a page can show "verified" / "unverified" without knowing what a claim is.
        record.step(
            index = (record.timeline().lastOrNull()?.index ?: 0) + 1,
            action = "done",
            effect = checked.verdict.name.lowercase(),
            target = checked.sources.firstOrNull()?.pkg,
        )
        onVerdict(checked)
        persist()
    }

    override fun onStopped(reason: String) {
        // No answer, so no verdict: `unverified` would claim the phone did not show something, which is not what
        // happened — the run simply ended.
        record.step(index = (record.timeline().lastOrNull()?.index ?: 0) + 1, action = "stopped", target = reason)
        persist()
    }

    /**
     * Writes the run's record, once, when it ends.
     *
     * Written at the end rather than per step: a record is read after the run, and a write per step would turn a
     * diagnostic artefact into file churn on the main thread's path. A run killed mid-flight simply has no record,
     * which is the honest outcome for a run that never finished.
     */
    private fun persist() {
        val target = store ?: return
        if (runId.isBlank()) return
        target.save(runId, record)
    }

    /**
     * The lines the owner is shown about a finished run.
     *
     * The unverified case is stated as what it is — "the screen did not show this" — and never as "this is wrong":
     * the check can prove a claim came from a screen, and it cannot prove an answer is correct.
     */
    fun verdictLines(language: String): List<String> {
        val checked = verdict ?: return emptyList()
        val chinese = language.startsWith("zh")
        return when (checked.verdict) {
            Grounding.Verdict.NothingToCheck -> emptyList()
            Grounding.Verdict.Verified -> {
                val where = checked.sources.mapNotNull { it.pkg }.distinct().joinToString(", ")
                listOf(
                    if (chinese) "答案里的内容在屏幕上核对到了${if (where.isEmpty()) "" else "（$where）"}"
                    else "The answer's claims were found on screen${if (where.isEmpty()) "" else " ($where)"}",
                )
            }
            Grounding.Verdict.Unverified -> listOf(
                if (chinese) {
                    "有 ${checked.ungrounded.size} 处内容没能在屏幕上核对到，请自己看一眼"
                } else {
                    "${checked.ungrounded.size} part(s) of the answer could not be found on screen; please check"
                },
            )
        }
    }
}
