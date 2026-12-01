package dev.pocketagent.contracts

/** Result of asking the owner to authenticate an [Approval]. */
enum class AuthResult {
    /** The owner authenticated with a strong biometric or device credential. */
    SUCCESS,

    /** The owner dismissed the prompt. */
    CANCEL,

    /** The prompt failed (lockout, error) without a decision. */
    FAIL,

    /**
     * Nobody answered before the card's own window ran out.
     *
     * Deliberately not [CANCEL]: the owner did not say no, so nothing may tell them they refused — the model is
     * told the confirmation expired and may ask again (B3, 11-29 walk: an unanswered card read as a refusal).
     */
    EXPIRED,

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
    /**
     * True when this ticket may only be spent by the owner's own confirmation, in every approval mode.
     *
     * Today every send is issued with this set: the words on a card can be typed by the owner or read off another
     * screen, and until trusted production data can tell those two apart, an automatic approver must never stand
     * in for a person on a send. The authenticator reads it and only answers with the owner's own SUCCESS; the
     * send guard refuses a send whose answer is not provably the owner's.
     */
    val requiresHumanConfirmation: Boolean = false,
    /**
     * Whether the send rules class this action as the press that sends a message; what the card is about.
     *
     * A cross-app run puts every sensitive tap in front of the owner, and a tap that is not a send (a delete, a
     * follow) has no recipient or message: its card says what will be pressed instead (11-22). A host with no send
     * path keeps the send card it always showed.
     */
    val isSend: Boolean = true,
    /**
     * Which approval & post-dispatch verification contract this ticket carries.
     *
     * Defaults to [ApprovalContract.Send] so existing callers remain source-compatible while non-chat sensitive
     * actions (e-commerce checkout, settings destructive taps, unlabeled icon taps) bind target/window/screen state
     * via [ApprovalContract.GenericSensitiveAction] instead of failing `effect_unobservable`.
     */
    val contract: ApprovalContract = ApprovalContract.Send,
) {
    /** True when the monotonic TTL has elapsed at [nowElapsed]. */
    fun isExpired(nowElapsed: Long): Boolean = nowElapsed >= ttlElapsed
}

/** Verification contract bound into an [Approval] ticket. */
sealed interface ApprovalContract {
    /** Messaging/submit contract: requires conversation recipient/body or editor submit effect. */
    data object Send : ApprovalContract

    /** Non-chat sensitive action contract: binds target description, bounds, foreground window hash, and pre-screen signature. */
    data class GenericSensitiveAction(
        val targetDescription: String,
        val targetBounds: Bounds,
        val windowIdentityHash: String,
        val beforeScreenSignature: String,
        val targetHint: String? = null,
        val targetStateDescription: String? = null,
        val targetEnabled: Boolean = true,
    ) : ApprovalContract

    /** Outward system intent contract. */
    data object SystemIntent : ApprovalContract
}
