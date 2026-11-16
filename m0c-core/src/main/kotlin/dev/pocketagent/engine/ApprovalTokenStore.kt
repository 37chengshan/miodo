package dev.pocketagent.engine

import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.EffectDigest
import dev.pocketagent.contracts.TargetDigest

/** Outcome of trying to spend an approval exactly once. */
sealed interface TokenDecision {
    data class Valid(val approval: Approval) : TokenDecision

    data class Rejected(val reason: String) : TokenDecision
}

/**
 * In-memory single-consumption store for approval tokens.
 *
 * The store is the authority: [Approval.consumed] is only a snapshot. Checks run
 * in the order replay → expiry → epoch → digests so a stale or replayed token
 * cannot be distinguished into a weaker reason.
 */
class ApprovalTokenStore(
    /** Test-only mutation hook: when true, consumption is not recorded. */
    private val skipConsume: () -> Boolean = { false },
) {
    private val lock = Any()
    private val consumed = mutableSetOf<String>()

    fun consume(
        approval: Approval,
        now: Long,
        epoch: Long,
        targetDigest: TargetDigest,
        effectDigest: EffectDigest,
        skipEpochCheck: Boolean = false,
    ): TokenDecision =
        synchronized(lock) {
            val ignoringConsumption = skipConsume()
            if (!ignoringConsumption && (approval.consumed || consumed.contains(approval.approvalId))) {
                return TokenDecision.Rejected("consumed")
            }
            if (approval.isExpired(now)) return TokenDecision.Rejected("expired")
            if (!skipEpochCheck && approval.epoch != epoch) {
                return TokenDecision.Rejected("epoch_mismatch")
            }
            if (approval.targetDigest != targetDigest) {
                return TokenDecision.Rejected("target_digest_mismatch")
            }
            if (approval.effectDigest != effectDigest) {
                return TokenDecision.Rejected("effect_digest_mismatch")
            }
            if (!ignoringConsumption) consumed.add(approval.approvalId)
            TokenDecision.Valid(
                if (ignoringConsumption) approval else approval.copy(consumed = true),
            )
        }

    fun isConsumed(approvalId: String): Boolean = synchronized(lock) { consumed.contains(approvalId) }
}
