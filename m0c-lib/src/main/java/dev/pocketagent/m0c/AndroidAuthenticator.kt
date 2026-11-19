package dev.pocketagent.m0c

import android.util.Log
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.AuthResult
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

    private class Pending(val approval: Approval) {
        val latch = CountDownLatch(1)
        @Volatile
        var result: AuthResult? = null

        fun complete(result: AuthResult) {
            this.result = result
            latch.countDown()
        }

        fun await(): AuthResult {
            latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            return result ?: AuthResult.CANCEL
        }
    }

    override fun requestAuth(approval: Approval): AuthResult {
        // 完全放手 (tt 2026-11-19): read live, so switching it off takes effect for the very next request.
        // What is skipped is the *person* — capsule, ApprovalActivity, unlock. Every check downstream still
        // runs, which is why an auto-approval cannot send twice.
        if (handsOffApproves(HandsOffPref.get(service))) return approveAutomatically(approval)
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
            ),
        )
        service.onMain { ui.showApproval(approval, this) }
        val result = request.await()
        service.noteAuthReturned()
        service.onMain { ui.hide() }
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

    /**
     * The three effects of a self-approval, in the order and at the moments the owner's unlock produces them.
     *
     * The journal line and the event are best-effort (a recorder that is not running must not turn an approval
     * into a failure), while `noteAuthReturned` deliberately is not wrapped: it is the E2E's arm-the-pause hook,
     * and a run that silently skipped it would report success for a scenario that never ran.
     */
    private val autoApprover = HandsOffAutoApprover(
        record = { stage, fields ->
            runCatching { service.recorder.record(stage, fields) }
        },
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
        private const val TIMEOUT_SECONDS = 30L
    }
}
