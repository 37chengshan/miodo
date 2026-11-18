package dev.pocketagent.m0c

import android.util.Log
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Authenticator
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
