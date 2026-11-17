package dev.pocketagent.m0c

import dev.pocketagent.contracts.Approval

/** What the capsule buttons can do to the pending approval. */
interface ApprovalActions {
    fun allow()
    fun deny()
    fun stop()
}

/**
 * PLACEHOLDER approval surface. The coordinator replaces this with the real
 * capsule design; the engine only depends on this interface.
 */
interface ApprovalUi {
    fun showApproval(approval: Approval, actions: ApprovalActions)
    fun showDemo(text: String, actions: ApprovalActions)
    fun hide()
}
