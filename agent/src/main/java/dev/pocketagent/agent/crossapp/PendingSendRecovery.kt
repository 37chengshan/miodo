package dev.pocketagent.agent.crossapp

/**
 * What a new process may do with sends the old process had already reserved, and nothing more.
 *
 * The ledger is the durable record; this is the one adapter the host reads at start (to show "I tapped send and
 * could not confirm") and after a fresh screen (to settle from evidence). It deliberately exposes **no** send
 * method: an unresolved reservation, including one turned `Unknown` by a link drop, can only be settled read-only
 * or left blocking. Replaying it is not a recovery.
 */
class PendingSendRecovery(private val ledger: SendLedger) {

    /** Keys that may have reached the screen and still have no proof. */
    fun pending(): List<String> = ledger.unconfirmed()

    /** Blocking records whose recovery snapshot is missing or undecryptable and thus require owner review. */
    fun unrecoverablePending(): List<SendLedger.UnrecoverablePending> = ledger.unrecoverablePending()

    /** Whether these exact words to this exact conversation are already reserved by an earlier process. */
    fun blocks(draft: ApprovedSend): Boolean = ledger.conflicts(draft)

    /** Private owner-review data, retained across restart; never exposed to a model tool or diagnostics. */
    fun snapshot(key: String): SendRecoverySnapshot? = ledger.recoverySnapshot(key)

    internal fun resolveFromOwner(snapshot: SendRecoverySnapshot, result: DeliveryResult): Boolean =
        ledger.resolveFromOwner(snapshot, result)

    /** Resolves a blocking record when its recovery snapshot is missing or undecryptable, after owner authentication. */
    fun resolveUnrecoverableFromOwner(key: String, result: DeliveryResult): Boolean =
        ledger.resolveUnrecoverableFromOwner(key, result)

    /** Resolves an unrecoverable blocking record only when [ownerConfirmed] is explicitly true. */
    fun resolveUnrecoverableFromOwner(key: String, result: DeliveryResult, ownerConfirmed: Boolean): Boolean =
        ledger.resolveUnrecoverableFromOwner(key, result, ownerConfirmed)

    fun settlePersistedFromScreen(after: dev.pocketagent.contracts.Observation, conversations: ConversationReader, bubbles: BubbleReader): Map<String, DeliveryResult> =
        pending().mapNotNull { key -> ledger.reconcilePersisted(key, after, conversations, bubbles)?.let { key to it } }.toMap()

    /**
     * Mark a send whose reply was lost as Unknown.
     *
     * The write-ahead state was `Dispatching`; a link drop or a process death must end in the one answer that
     * forbids a replay, not in a state a new run could mistake for "not sent".
     */
    fun linkDropped(draft: ApprovedSend): Boolean =
        ledger.record(draft.ledgerKey, DeliveryResult.Unknown, draft)

    /**
     * Settle one reservation from two screens, read-only.
     *
     * Delegates to [SendLedger.reconcile]; it never sends and never rewrites a settled record. A null answer means
     * the record was already settled or the screens prove nothing, and the reservation keeps blocking either way.
     */
    fun settleFromScreen(
        key: String,
        before: dev.pocketagent.contracts.Observation,
        after: dev.pocketagent.contracts.Observation,
        approved: ApprovedSend? = null,
        bubbles: BubbleReader = BubbleReader.ByRef,
        conversations: ConversationReader = ConversationReader.ByRef,
    ): DeliveryResult? = ledger.reconcile(key, before, after, approved, bubbles, conversations)
}
