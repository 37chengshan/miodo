package dev.pocketagent.contracts

/** Injectable time source. The engine never calls `System.currentTimeMillis()`. */
interface Clock {
    fun now(): Long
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
    fun dispatch(request: ActionRequest): ActionResult
}

/**
 * Shows the owner's authentication surface for [approval]. Returns only after a
 * decision; [AuthResult.NO_SECURE_LOCK] means no allow path exists on this
 * device. Implementations must not consume or mutate the approval.
 */
interface Authenticator {
    fun requestAuth(approval: Approval): AuthResult
}

/**
 * Append-only journal storage. [append] must be durable before returning: the
 * gate writes `dispatched` ahead of touching [InputBackend]. [readAll] may ignore
 * a truncated final line produced by a crash mid-append.
 */
interface JournalStore {
    fun append(event: JournalEvent)

    fun readAll(): List<JournalEvent>
}
