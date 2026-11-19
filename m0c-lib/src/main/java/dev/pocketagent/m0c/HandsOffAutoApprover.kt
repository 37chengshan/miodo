package dev.pocketagent.m0c

import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.HandsOff
import dev.pocketagent.contracts.JournalEvent
import dev.pocketagent.contracts.JournalStore
import dev.pocketagent.contracts.Stage

/**
 * The self-approval path (完全放手): no capsule, no activity, no unlock. One journal line, one event, one
 * "authentication returned" note, then the same [AuthResult.SUCCESS] the owner's unlock produces downstream.
 *
 * The journal line is a real [Stage.APPROVAL_AUTO] event on the same store the engine writes, not a line in the
 * E2E evidence file: afterwards, reading the journal alone must answer "was a person asked". It carries the four
 * facts the capsule would have shown, so an action nobody was asked about is still explained.
 *
 * The one effect that must not silently regress is the note: the E2E's "pause between app and IME" hook arms on
 * it, so an auto-approval that skipped it would make the "button changed after approval → not sent" scenario
 * skip itself and report success.
 *
 * Effects are injected so this is testable without a service, an Activity or a display.
 */
class HandsOffAutoApprover(
    private val store: () -> JournalStore?,
    private val clock: Clock,
    private val event: (type: String, fields: Map<String, String>) -> Unit,
    private val authReturned: () -> Unit,
) {
    fun approve(approval: Approval): AuthResult {
        val fields = HandsOff.journalFields(
            approvalId = approval.approvalId,
            recipient = approval.effectDigest.recipient,
            body = approval.effectDigest.body,
            targetPkg = approval.action.target.pkg,
        )
        // Best-effort: a journal that is not running must not turn an approval into a failure. The decision
        // stands; the evidence is what is missing, and it is missing visibly (no APPROVAL_AUTO line).
        runCatching {
            store()?.append(
                JournalEvent(
                    at = clock.now(),
                    taskId = approval.taskId,
                    actionId = approval.action.actionId,
                    stage = Stage.APPROVAL_AUTO,
                    detail = fields.mapValues { it.value?.toString().orEmpty() },
                ),
            )
        }
        event(
            HandsOff.EVENT,
            mapOf(
                "app" to approval.action.target.pkg,
                "to" to approval.effectDigest.recipient,
                "body" to approval.effectDigest.body,
            ),
        )
        // Same moment as the owner's unlock. Deliberately not wrapped: this is the E2E's arm-the-pause hook.
        authReturned()
        return AuthResult.SUCCESS
    }
}
