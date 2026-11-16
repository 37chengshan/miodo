package dev.pocketagent.contracts

/** Injectable time source. The engine never calls `System.currentTimeMillis()`. */
interface Clock {
    fun now(): Long

    /**
     * Monotonic clock used for approval expiry. Defaults to [now] for simple
     * fakes; Android uses `SystemClock.elapsedRealtime()`.
     */
    fun elapsedRealtime(): Long = now()
}

/**
 * Produces [Observation]s. Implementations must not return own-UI windows in
 * [Observation.elements] and must set [Window.ownedByUs] for pocket-agent's own
 * windows.
 */
interface ObservationBackend {
    fun observe(taskId: String, epoch: Long): Observation
}

/**
 * Performs one action on the device. Called by the dispatch gate only, after the
 * gate has journaled `dispatched` (write-ahead). Implementations must be
 * idempotency-hostile: the gate guarantees at most one call per approved action.
 */
interface InputBackend {
    /**
     * @param sensitive true when the core classified this as requiring approval;
     *   sensitive actions may be injected at most once and must never be retried
     *   when the acknowledgement is uncertain.
     * @param canEnqueue last-moment cancellation guard, called immediately before
     *   the physical event is enqueued.
     */
    fun dispatch(
        request: ActionRequest,
        sensitive: Boolean,
        policy: InputPolicy = InputPolicy(),
        canEnqueue: () -> Boolean = { true },
    ): ActionResult
}

/** Test-only injection behavior; production defaults are safe. */
data class InputPolicy(
    val allowReinjectOnMissingAck: Boolean = false,
)

/**
 * Shows the owner's authentication surface for [approval]. Returns only after a
 * decision; [AuthResult.NO_SECURE_LOCK] means no allow path exists on this
 * device. Implementations must not consume or mutate the approval.
 */
interface Authenticator {
    fun requestAuth(approval: Approval): AuthResult
}

/**
 * Append-only journal storage. [append] must reach the filesystem before
 * returning: the gate writes `dispatched` ahead of touching [InputBackend].
 * Implementations guarantee process-crash durability (flushed/closed streams),
 * not power-loss fsync durability. [readAll] may ignore a truncated final line
 * produced by a crash mid-append; malformed middle lines are treated as
 * best-effort recovery evidence, not as a checksum.
 */
interface JournalStore {
    fun append(event: JournalEvent)

    fun readAll(): List<JournalEvent>
}
