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
 * Expiry uses the monotonic clock by default, so a wall-clock rollback cannot
 * extend a ticket. [useWallClockExpiry] exists only for the oracle's mutation.
 */
class ApprovalTokenStore(
    /** Test-only mutation hook: when true, consumption is not recorded. */
    private val skipConsume: () -> Boolean = { false },
) {
    private val lock = Any()
    private val consumed = mutableSetOf<String>()

    fun consume(
        approval: Approval,
        nowWall: Long,
        nowElapsed: Long,
        epoch: Long,
        targetDigest: TargetDigest,
        effectDigest: EffectDigest,
        skipEpochCheck: Boolean = false,
        useWallClockExpiry: Boolean = false,
    ): TokenDecision =
        synchronized(lock) {
            val ignoringConsumption = skipConsume()
            if (!ignoringConsumption && (approval.consumed || consumed.contains(approval.approvalId))) {
                return TokenDecision.Rejected("consumed")
            }
            val expired = if (useWallClockExpiry) {
                nowWall >= approval.ttl
            } else {
                nowElapsed >= approval.ttlElapsed
            }
            if (expired) return TokenDecision.Rejected("expired")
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
