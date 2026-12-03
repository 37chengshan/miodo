package dev.pocketagent.engine

import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.RecoveryRecord

/**
 * Task-level configuration. [ownPackage] is pocket-agent's package; targets in it
 * are rejected as own-UI. [targetPackage] is the app the plan is acting on; it is
 * only a fallback for recovery, every request carries its own target package.
 */
data class EngineConfig(
    val taskId: String,
    val ownPackage: String,
    val targetPackage: String,
    val epoch: Long = 1L,
    val approvalTtlMillis: Long = 30_000L,
    /** App-specific conversation title ref (m0target: dev.pocketagent.m0target:id/title). */
    val recipientRef: String? = null,
    /**
     * Whitelist for the single-APK build where the target activity ships inside our own
     * APK. Only windows whose [dev.pocketagent.contracts.Window.activity] equals this
     * component (and which carry the inbox task affinity, checked by the backend) are
     * legitimate targets. Every other window of [ownPackage] stays own UI: the engine
     * refuses targets in it and fails an observation that contains it. Null (the
     * default) keeps G12 strict: the whole own package is own UI.
     *
     * Example: `dev.pocketagent.appui/dev.pocketagent.appui.inbox.InboxActivity`.
     */
    val targetActivity: String? = null,

    /**
     * S3: the live source of virtual-display bindings.
     *
     * It is a *source*, not a set: the engine re-reads it at precheck, after authentication and before the commit,
     * so a lease that expires or a display id that is reused mid-approval cancels the action. [DisplayBindings.NONE]
     * (the default) keeps the hands-off world, where only the main display is dispatchable.
     */
    val displayBindings: dev.pocketagent.contracts.DisplayBindings = dev.pocketagent.contracts.DisplayBindings.NONE,

    /**
     * How the engine answers "which app would receive this system intent" before it asks the owner anything.
     *
     * [dev.pocketagent.sysintent.IntentHandlerResolver.UNKNOWN] is the default so an engine-only host (a JVM
     * replay, a preview) still works: it cannot look, and "cannot look" must not refuse a task. The device wires
     * this to the PackageManager, and the input layer repeats the same check at commit time — where a real answer
     * always exists — so this is never the last word on a phone.
     */
    val intentHandlers: dev.pocketagent.sysintent.IntentHandlerResolver =
        dev.pocketagent.sysintent.IntentHandlerResolver.UNKNOWN,

    /**
     * M08a: the send guard the gate asks before a send is prepared, or [SendGuard.NONE] when this host has no send
     * path. The app layer supplies a [SendGuard] that compares the approved draft with a fresh screen.
     */
    val sendGuard: SendGuard = SendGuard.NONE,

    /** Reject observations older than this many wall-clock millis. */
    val observationMaxAgeMillis: Long = 15_000L,
    val serviceSessionId: String = "default",
) {
    /** True when a co-hosted target activity is whitelisted (single-APK build). */
    val coHostedTarget: Boolean get() = targetActivity != null

    init {
        require(taskId.isNotBlank()) { "taskId must not be blank" }
        require(ownPackage.isNotBlank()) { "ownPackage must not be blank" }
        require(targetPackage.isNotBlank()) { "targetPackage must not be blank" }
        require(epoch >= 1L) { "epoch must be >= 1" }
        require(approvalTtlMillis > 0L) { "approvalTtlMillis must be > 0" }
    }
}

/**
 * Task state owned by the engine. Denial resolves back to [IDLE] because nothing
 * is pending anymore; the `denied` fact lives in the journal.
 */
enum class TaskState {
    IDLE,
    AWAITING_APPROVAL,
    AUTHORIZED,
    COMPLETED,
    UNKNOWN,
    STOPPED,
    DENIED,
    EXPIRED,
    HANDOFF,
    REJECTED,
    NEEDS_RECONCILE,
    NEEDS_OWNER,
}

/** Result of submitting one action through the engine. */
data class FlowResult(
    val state: TaskState,
    val action: ActionResult,
    val approval: Approval? = null,
    val sendBaseline: SendDispatchBaseline? = null,
)

/** The exact observation admitted at the physical-send boundary. Keep its private contents out of result logs. */
class SendDispatchBaseline(val observation: dev.pocketagent.contracts.Observation) {
    override fun toString(): String = "SendDispatchBaseline"
}

/** Result of rebuilding the engine state from the journal. */
data class RecoveryOutcome(
    val state: TaskState,
    val record: RecoveryRecord,
)

/**
 * Test-only mutation switches. All default to off; each one disables a safety
 * property so the oracle's mutation matrix can prove the tests detect it.
 * Production code must never construct this with a non-default value.
 */
data class Mutations(
    val skipRecheck: Boolean = false,
    val skipTokenConsume: Boolean = false,
    val skipStopCheck: Boolean = false,
    val skipEpochCheck: Boolean = false,
    val skipSubtreeSensitivity: Boolean = false,
    val skipEnqueueRevalidate: Boolean = false,
    val allowReinjectOnMissingAck: Boolean = false,
    val lenientReconcile: Boolean = false,
    val wallClockExpiry: Boolean = false,
    val unknownSemanticsAsSafe: Boolean = false,
    val validateBeforePreparation: Boolean = false,
    val editorActionAnyRole: Boolean = false,
    val nullRevalidateForSafe: Boolean = false,
    val anyHitLabelMakesSafe: Boolean = false,
    val capturedEpoch: Boolean = false,
    val cachedPrepCoordinates: Boolean = false,
    val waitUnderCommitLock: Boolean = false,
)

/**
 * Test-only barrier at the commit boundary. Called after the `dispatched` journal
 * line is persisted and before the enqueue revalidation / physical event.
 */
fun interface AdmissionHooks {
    fun afterFinalObservation(taskId: String, actionId: String)

    companion object {
        val NONE = AdmissionHooks { _, _ -> }
    }
}

fun interface EngineHooks {
    fun beforeEnqueue(taskId: String, actionId: String)

    companion object {
        val NONE = EngineHooks { _, _ -> }
    }
}
