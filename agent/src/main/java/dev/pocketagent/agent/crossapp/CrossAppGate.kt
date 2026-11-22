package dev.pocketagent.agent.crossapp

import dev.pocketagent.agent.CrossAppAnswer
import dev.pocketagent.agent.CrossAppApp
import dev.pocketagent.agent.CrossAppPrompt
import kotlinx.coroutines.CompletableDeferred

/**
 * M07b: the owner's cross-app confirmation, as a single-use request.
 *
 * The card shows an ordered list and one request id. Both answers carry that id; an id that is not the pending one,
 * was already used, or belongs to a run that is over changes nothing and returns [CrossAppAnswer.Stale]. A request
 * that is cancelled (stop, a new run, a failed launch) can never be approved afterwards.
 *
 * One object per session, guarded: the UI answers on Main, the run awaits on the loop thread.
 */
class CrossAppGate {

    private val lock = Any()
    private var pending: Pending? = null
    private var shown: CrossAppPrompt? = null

    private class Pending(
        val request: CrossAppPrompt,
        val answer: CompletableDeferred<CrossAppAnswer> = CompletableDeferred(),
    )

    /** The prompt the UI should show, or null when there is nothing to approve. */
val prompt: CrossAppPrompt?
        get() = synchronized(lock) { shown }

    /**
     * Puts a request in front of the owner. A previous unanswered request is cancelled first: two live cards for
     * two runs would let a tap meant for one approve the other.
     */
    fun open(requestId: String, runId: String, epoch: Long, apps: List<CrossAppApp>): CrossAppPrompt {
        synchronized(lock) {
            pending?.answer?.complete(CrossAppAnswer.Stale)
            val request = CrossAppPrompt(requestId, runId, epoch, apps)
            pending = Pending(request)
            shown = request
            return request
        }
    }

    /** Suspends until the owner answers, or until [cancel]. */
    suspend fun await(): CrossAppAnswer {
        val answer = synchronized(lock) { pending?.answer } ?: return CrossAppAnswer.Stale
        return answer.await()
    }

    /** The owner approved the listed apps. The request id, run and epoch must all still be the live ones. */
    fun approve(requestId: String, runId: String, epoch: Long): CrossAppAnswer =
        settle(requestId, runId, epoch, CrossAppAnswer.Approved)

    fun deny(requestId: String, runId: String, epoch: Long): CrossAppAnswer =
        settle(requestId, runId, epoch, CrossAppAnswer.Denied)

    private fun settle(requestId: String, runId: String, epoch: Long, answer: CrossAppAnswer): CrossAppAnswer {
        synchronized(lock) {
            val live = pending ?: return CrossAppAnswer.Stale
            if (live.request.requestId != requestId ||
                live.request.runId != runId ||
                live.request.epoch != epoch ||
                !live.answer.isActive
            ) {
                return CrossAppAnswer.Stale
            }
            val state = when (answer) {
                CrossAppAnswer.Approved -> CrossAppPrompt.State.Approved(
                    live.request.apps.map { it.pkg }.toSet(),
                )
                CrossAppAnswer.Denied -> CrossAppPrompt.State.Denied
                CrossAppAnswer.Stale -> return CrossAppAnswer.Stale
            }
            pending = null
            shown = live.request.copy(state = state)
            live.answer.complete(answer)
            return answer
        }
    }

    /**
     * The run is over (stop, reset, a new run, a failed stage): the card is marked cancelled and the id is used up.
     */
    fun cancel(runId: String? = null) {
        synchronized(lock) {
            val live = pending ?: return
            if (runId != null && live.request.runId != runId) return
            pending = null
            shown = live.request.copy(state = CrossAppPrompt.State.Cancelled)
            live.answer.complete(CrossAppAnswer.Stale)
        }
    }

    /** The run ended normally: the card is no longer shown (it was answered or cancelled). */
    fun clear() {
        synchronized(lock) {
            pending = null
            shown = null
        }
    }
}
