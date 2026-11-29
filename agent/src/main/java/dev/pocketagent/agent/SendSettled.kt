package dev.pocketagent.agent

import dev.pocketagent.agent.display.LoopHandback
import dev.pocketagent.agent.display.LoopResult
import dev.pocketagent.contracts.Observation

/**
 * Whether a send task's run ever settled a send.
 *
 * The only "sent" a send task may report is the ledger's, written by the settlement after the tap. A model that
 * answers done without tapping send — or after a tap the guard did not see as a send — has proved nothing went
 * out, so that Done is reported as unconfirmed rather than as a delivery (11-22, OCR on the cross-app send stage;
 * the single-app send had the same hole).
 */
class SendSettled {
    @Volatile
    var settled: Boolean = false
        private set
    @Volatile
    private var failedSettlement: LoopResult.HandedBack? = null

    fun wrap(settle: (String, Observation, Observation?) -> LoopResult): (String, Observation, Observation?) -> LoopResult =
        { key, before, after -> settle(key, before, after).also {
            if (it is LoopResult.HandedBack) failedSettlement = it
            settled = true
        } }

    /**
     * The run's result, with a model's unsettled "done" downgraded.
     *
     * The owner's own "I finished it myself" is not the model's claim and is kept (11-22, OCR): the session already
     * words it without claiming a verified delivery. [onDowngrade] lets the run's record follow the downgrade, since
     * the loop recorded the model's done before this verdict existed.
     */
    fun verdict(result: LoopResult, sendsMessage: Boolean, onDowngrade: (String) -> Unit = {}): LoopResult =
        if ((sendsMessage || settled) && result is LoopResult.Done && !result.ownerFinished) {
            val failure = failedSettlement ?: if (!settled) unconfirmed() else null
            if (failure != null) onDowngrade(failure.detail ?: UNCONFIRMED)
            failure ?: result
        } else result

    private fun unconfirmed() = LoopResult.HandedBack(LoopHandback.UNCERTAIN, UNCONFIRMED)

    companion object {
        const val UNCONFIRMED = "send_unconfirmed"
    }
}
