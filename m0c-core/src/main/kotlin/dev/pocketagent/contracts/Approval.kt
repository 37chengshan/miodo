package dev.pocketagent.contracts

/** Result of asking the owner to authenticate an [Approval]. */
enum class AuthResult {
    /** The owner authenticated with a strong biometric or device credential. */
    SUCCESS,

    /** The owner dismissed the prompt. */
    CANCEL,

    /** The prompt failed (lockout, error) without a decision. */
    FAIL,

    /** No secure lock screen is configured, so no allow path exists. */
    NO_SECURE_LOCK,
}

/**
 * The capability ticket the owner grants for exactly one action.
 *
 * - [ttl] is the absolute expiry instant in [Clock] milliseconds (not a
 *   duration); after it the token can no longer be consumed.
 * - [targetDigest] and [effectDigest] bind the ticket to one element and one
 *   observed effect. They are recomputed from the device, not copied from the
 *   plan.
 * - [consumed] is a snapshot flag; the authoritative single-consumption state
 *   lives in the token store, which is what makes replay rejection atomic.
 */
data class Approval(
    val approvalId: String,
    val taskId: String,
    val epoch: Long,
    val ttl: Long,
    val action: ActionRequest,
    val targetDigest: TargetDigest,
    val effectDigest: EffectDigest,
    val authResult: AuthResult? = null,
    val consumed: Boolean = false,
    val serviceSessionId: String = "default",
    /** Generation of the observation the approval was derived from. */
    val observedGeneration: Long = 1L,
    /** Incarnation of that observation backend. */
    val observedIncarnation: String = "default",
    /** Monotonic time when the approval was issued. */
    val issuedElapsed: Long = 0L,
    /** Absolute monotonic expiry instant; immune to wall-clock rollback. */
    val ttlElapsed: Long = Long.MAX_VALUE,
    /**
     * The virtual-display binding this approval was granted against, frozen.
     *
     * VD-MB-S3 round 2: the gate re-reads the live binding after authentication and again before the commit; it
     * must still equal this, or a screen that was replaced, rebound or reused under the same display id would
     * inherit an approval meant for its predecessor.
     */
    val displayBinding: dev.pocketagent.contracts.DisplayBinding? = null,
) {
    /** True when the monotonic TTL has elapsed at [nowElapsed]. */
    fun isExpired(nowElapsed: Long): Boolean = nowElapsed >= ttlElapsed
}
