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
    /**
     * M02: where the run's live progress goes. The observer already exists once per run, so the card's progress
     * rides the same handle rather than a second callback with its own lifecycle.
     */
    private val progressSink: (RunProgress) -> Unit = {},
    private val toolStarted: (String) -> Unit = {},
    private val toolFinished: (dev.pocketagent.agent.ToolActivityState) -> Unit = {},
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

    /**
     * A blank frame is a read that produced no screen (PhoneGo 5283a24, MIT).
     *
     * It goes into the timeline — the owner reading a slow run should see that the display was not drawing — and
     * deliberately *not* into the ledger: adding empty text would let a later answer "verify" against a screen
     * nobody could read.
     */
    override fun onBlank(step: Int) {
        record.step(index = step, action = "blank")
    }

    /**
     * M02: forwarded as-is. The record is about what the run *did* (screens and steps) and is read afterwards; the
     * card is about what it is doing right now, so progress is not written into the record.
     */
    override fun onProgress(progress: RunProgress) = progressSink(progress)
    override fun onToolStarted(label: String) = toolStarted(label)
    override fun onToolFinished(state: dev.pocketagent.agent.ToolActivityState) = toolFinished(state)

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
     * What the owner is told about a finished run, as **keys rather than sentences**.
     *
     * Copy belongs in `res/values`, and this module has a scanner that enforces it — which is how this got caught. A
     * `TextKey` plus its arguments is also the only shape that keeps the two languages honest: a sentence written
     * here in Chinese would silently be shown to an English build.
     *
     * The unverified case is worded as what the check can prove — "not found on screen" — and never as "this is
     * wrong": the check can show a claim came from a screen, and it cannot show an answer is correct.
     */
    fun verdictLines(): List<Pair<dev.pocketagent.agent.TextKey, List<String>>> {
        val checked = verdict ?: return emptyList()
        return when (checked.verdict) {
            Grounding.Verdict.NothingToCheck -> emptyList()
            Grounding.Verdict.Verified -> {
                val where = checked.sources.mapNotNull { it.pkg }.distinct().joinToString(", ")
                listOf(dev.pocketagent.agent.TextKey.VerdictVerified to listOf(where))
            }
            Grounding.Verdict.Unverified ->
                listOf(dev.pocketagent.agent.TextKey.VerdictUnverified to listOf(checked.ungrounded.size.toString()))
        }
    }
}
