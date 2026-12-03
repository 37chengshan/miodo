package dev.pocketagent.m0c

import android.util.Log
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.Authenticator
import dev.pocketagent.contracts.HandsOff
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Blocks the plan worker inside requestAuth while the capsule / ApprovalActivity
 * collect the owner's decision. The service main thread stays free for UI and
 * activity lifecycle callbacks.
 */
class AndroidAuthenticator(
    private val service: M0cService,
    private val ui: ApprovalUi,
) : Authenticator, ApprovalActions {
    private val lock = Any()
    private var pending: Pending? = null
    private var activityStarted = false
    @Volatile private var lastOwnerConfirmation: Approval? = null

    fun confirmedByOwner(approval: Approval): Boolean =
        lastOwnerConfirmation == approval.copy(authResult = null, consumed = false)

    private class Pending(val approval: Approval) {
        val latch = CountDownLatch(1)
        @Volatile
        var result: AuthResult? = null

        fun complete(result: AuthResult) {
            this.result = result
            latch.countDown()
        }

        /** True when the owner never answered: the wait ran out, nobody pressed "don't allow". */
        @Volatile
        var timedOut = false

        fun await(): AuthResult {
            latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            // B3: an unanswered card is an expiry, not the owner's "no". The engine gives it its own code, and the
            // model is told it may ask again; `timedOut` still lets the card close as "timeout".
            return result ?: AuthResult.EXPIRED.also { timedOut = true }
        }
    }

    override fun requestAuth(approval: Approval): AuthResult {
        // 完全放手 (tt 2026-11-19): read live, so switching it off takes effect for the very next request.
        // What is skipped is the *person* — capsule, ApprovalActivity, unlock. Every check downstream still
        // runs, which is why an auto-approval cannot send twice.
        lastOwnerConfirmation = null
        if (!approval.requiresHumanConfirmation && handsOffApproves(HandsOffPref.get(service))) {
            return approveAutomatically(approval)
        }
        val request = Pending(approval)
        synchronized(lock) {
            pending = request
            activityStarted = false
        }
        ApprovalSession.register(approval.approvalId) { result ->
            request.complete(result)
        }
        service.agentEvent(
            "agent-approval",
            mapOf(
                "app" to approval.action.target.pkg,
                "to" to approval.effectDigest.recipient,
                "body" to approval.effectDigest.body,
                // M08b: the ticket the session records the draft under, so the send guard can compare it with the
                // approval the gate holds. `recipientRef` is the app's conversation-title element, the one ref the
                // draft's conversation can be re-read through.
                "approvalId" to approval.approvalId,
                "runId" to approval.taskId,
                "epoch" to approval.epoch.toString(),
                "recipientRef" to (service.recipientRefFor(approval.action.target.pkg) ?: ""),
                // 11-22: a sensitive tap that is not a send gets a card naming the control instead of a message.
                "send" to approval.isSend.toString(),
                "action" to approval.action.target.label.orEmpty(),
            ),
        )
        service.onMain { ui.showApproval(approval, this) }
        val result = request.await()
        if (result == AuthResult.SUCCESS) lastOwnerConfirmation = approval
        service.noteAuthReturned()
        service.onMain { ui.hide() }
        // The chat's own card must close with the capsule. Without this it stayed live until the run ended (≈20 s
        // on 5560), and a late "Allow" there did nothing while the run later said the owner had refused.
        service.agentEvent(
            "agent-approval-end",
            mapOf(
                "approvalId" to approval.approvalId,
                "outcome" to when {
                    result == AuthResult.SUCCESS -> "allowed"
                    request.timedOut -> "timeout"
                    else -> "declined"
                },
            ),
        )
        synchronized(lock) {
            if (pending === request) pending = null
        }
        return result
    }

    /**
     * The self-approval path: no capsule, no activity, no unlock — one journal line and one event.
     *
     * The event carries exactly what the capsule would have shown (`app`, `to`, `body`), so the task card can
     * say "approved automatically" for the same step a human would have been asked about.
     */
    private fun approveAutomatically(approval: Approval): AuthResult {
        Log.i(M0cService.TAG, "approval-auto approval=${approval.approvalId}")
        return autoApprover.approve(approval)
    }

    private val autoApprover = HandsOffAutoApprover(
        store = { service.journal() },
        clock = M0cService.WallClock,
        event = { type, fields -> service.agentEvent(type, fields) },
        authReturned = { service.noteAuthReturned() },
    )

    override fun allow() {
        val request = synchronized(lock) {
            if (activityStarted) return
            activityStarted = true
            pending
        } ?: return
        Log.i(M0cService.TAG, "approval-allow approval=${request.approval.approvalId}")
        service.startApprovalActivity(request.approval)
    }

    override fun deny() {
        Log.i(M0cService.TAG, "approval-deny")
        service.finishApprovalActivity()
        current()?.complete(AuthResult.CANCEL)
    }

    override fun stop() {
        Log.i(M0cService.TAG, "approval-stop")
        service.currentEngine?.stop()
        service.recordStopMetrics("capsule-stop")
        service.finishApprovalActivity()
        // The core checks the stop latch before the auth result; CANCEL just
        // releases the blocked worker.
        current()?.complete(AuthResult.CANCEL)
    }

    fun abortPending() {
        current()?.complete(AuthResult.CANCEL)
    }

    private fun current(): Pending? = synchronized(lock) { pending }

    companion object {
        /**
         * How long the owner has to answer. 30 s was too tight for a person (5560: reading the card, then the PIN,
         * ran out twice). The approval itself lives 120 s (M0cService's approvalTtlMillis); this stays well inside
         * it so an answer given at the last second still finds a valid approval.
         */
        private const val TIMEOUT_SECONDS = 90L
    }
}
