package dev.pocketagent.m0c

import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.HandsOff

/**
 * The self-approval path (完全放手): no capsule, no activity, no unlock. One journal line, one event, one
 * "authentication returned" note, then the same [AuthResult.SUCCESS] the owner's unlock produces downstream.
 *
 * It lives here, taking the three effects as functions, because the one thing that must not silently regress is
 * that note: the E2E's "pause between app and IME" hook arms on it, so an auto-approval that skipped it would
 * make the "button changed after approval → not sent" scenario skip itself and report success.
 */
class HandsOffAutoApprover(
    private val record: (stage: String, fields: Map<String, Any?>) -> Unit,
    private val event: (type: String, fields: Map<String, String>) -> Unit,
    private val authReturned: () -> Unit,
) {
    fun approve(approval: Approval): AuthResult {
        record(
            HandsOff.JOURNAL_STAGE,
            HandsOff.journalFields(
                approvalId = approval.approvalId,
                recipient = approval.effectDigest.recipient,
                body = approval.effectDigest.body,
                targetPkg = approval.action.target.pkg,
            ),
        )
        event(
            HandsOff.EVENT,
            mapOf(
                "app" to approval.action.target.pkg,
                "to" to approval.effectDigest.recipient,
                "body" to approval.effectDigest.body,
            ),
        )
        authReturned()
        return AuthResult.SUCCESS
    }
}
