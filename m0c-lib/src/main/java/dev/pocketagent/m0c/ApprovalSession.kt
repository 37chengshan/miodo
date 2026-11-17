package dev.pocketagent.m0c

import dev.pocketagent.contracts.AuthResult

/**
 * Same-process bridge between ApprovalActivity and the service worker that is
 * blocked inside Authenticator.requestAuth.
 */
object ApprovalSession {
    private val lock = Any()
    private var approvalId: String? = null
    private var callback: ((AuthResult) -> Unit)? = null
    private var finishNanos: Long? = null

    fun register(approvalId: String, callback: (AuthResult) -> Unit) {
        synchronized(lock) {
            this.approvalId = approvalId
            this.callback = callback
        }
    }

    fun deliver(approvalId: String, result: AuthResult) {
        val target = synchronized(lock) {
            if (this.approvalId != approvalId) return
            this.approvalId = null
            callback.also { callback = null }
        }
        target?.invoke(result)
    }

    /** Activity records the instant finish() was called for the latency metric. */
    fun noteFinish(nanos: Long) {
        synchronized(lock) { finishNanos = nanos }
    }

    fun consumeFinishNanos(): Long? {
        synchronized(lock) {
            val value = finishNanos
            finishNanos = null
            return value
        }
    }

    fun pendingApprovalId(): String? = synchronized(lock) { approvalId }
}
