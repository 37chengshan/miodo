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

    /** Latest generation produced by this backend, or null if unsupported. */
    fun latestGeneration(): Long? = null

    /** Latest device-content version, or null if unsupported. */
    fun latestContentVersion(): Long? = null
}

/**
 * What one virtual display is bound to *right now*.
 *
 * [leaseId] identifies the helper/connection that created the screen; [incarnation] identifies the backend
 * instance observing it. Either changing means a different screen, even when the display id is reused — which is
 * exactly how an approval captured against the old screen could otherwise land on the new one.
 */
data class DisplayBinding(val displayId: Int, val leaseId: String, val incarnation: String)

/**
 * The live source of display bindings.
 *
 * VD-MB-S3 round 2: the engine no longer keeps a copied set of bound displays. It asks this every time it needs
 * the answer — at precheck, when authentication returns, and immediately before the commit — so a lease that
 * expires, a helper that exits, a link that drops or a display id that is reused mid-approval all cancel the
 * action instead of silently re-targeting it. Returning null means "not bound", which is the fail-closed answer.
 */
fun interface DisplayBindings {
    fun currentBinding(displayId: Int): DisplayBinding?

    companion object {
        /** Nothing is bound: the hands-off world, where only the main display is dispatchable. */
        val NONE: DisplayBindings = DisplayBindings { null }
    }
}

/** S3 observation port bound to one display for a single backend incarnation. */
interface DisplayObservationBackend : ObservationBackend {
    val displayId: Int

    /** Null after invalidation or lease loss, until the backend captures a coherent snapshot. */
    fun currentStamp(): ObservationStamp?
}

/**
 * Performs one action on the device. Called by the dispatch gate only, after the
 * gate has journaled `dispatched` (write-ahead). Implementations must be
 * idempotency-hostile: the gate guarantees at most one call per approved action.
 */
/** Opaque, already-prepared input; preparing it must not touch the target. */
interface InputPreparation {
    val description: String
}

sealed interface InputPreparationResult {
    data class Ready(val preparation: InputPreparation) : InputPreparationResult

    data class Failed(val result: ActionResult) : InputPreparationResult
}

/**
 * Two-phase input backend:
 *
 * 1. [prepare] performs every wait/layout/resolve step and must have NO
 *    effectful input (no focus/click/gesture/IME action). [cancelled] is polled
 *    throughout preparation so a stop aborts it.
 * 2. [commit] is called inside the engine's serialized commit lock, after the
 *    final effect/task/epoch/stop/expiry validation, and performs exactly one
 *    physical injection. Sensitive actions must never be retried when the
 *    acknowledgement is uncertain; [InputPolicy] exists only for mutations.
 */
interface InputCommit {
    /** True only when this commit refused before invoking an API that could perform the requested input. */
    val confirmedNoInput: Boolean get() = false

    /** Waits for the physical acknowledgement outside the commit lock. */
    fun awaitResult(): ActionResult
}

interface InputBackend {
    fun prepare(
        request: ActionRequest,
        sensitive: Boolean,
        policy: InputPolicy = InputPolicy(),
        cancelled: () -> Boolean = { false },
    ): InputPreparationResult

    /**
     * Binds prepared geometry to the final observed state before the serialized
     * commit. Runs without the commit lock; may observe/wait.
     */
    /**
     * Pure, data-only rebind of prepared intent to the final observation. It must
     * not observe, call the platform, or wait.
     */
    fun rebind(
        preparation: InputPreparation,
        finalObservation: Observation,
    ): InputPreparationResult = InputPreparationResult.Ready(preparation)

    /**
     * Called inside the commit admission lock: cheap final checks and exactly one
     * physical enqueue. Must not wait for observations or acknowledgements.
     */
    fun commit(
        preparation: InputPreparation,
        policy: InputPolicy = InputPolicy(),
        guard: () -> Boolean = { true },
    ): InputCommit
}

/** Test-only injection behavior; production defaults are safe. */
data class InputPolicy(
    val allowReinjectOnMissingAck: Boolean = false,
    /** Set only by DispatchGate from a fresh OCR send target and successful owner approval. */
    val approvedPixelSend: Boolean = false,
    /**
     * Set only by DispatchGate: the approval was needed solely because the target is unlabeled and nothing sensitive
     * is on or around it (`SensitivityReason.UNKNOWN`, generic contract, not a send). Such a target has no label for
     * a semantic click to bind, so without this it could never be tapped at all (JD's search box, tt 11-30). Sends,
     * submit words and anything overlapping them keep the semantic-click-only rule.
     */
    val unlabeledTapAllowed: Boolean = false,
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
