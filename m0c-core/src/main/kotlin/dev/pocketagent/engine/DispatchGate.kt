package dev.pocketagent.engine

import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.EffectDigest
import dev.pocketagent.contracts.InputBackend
import dev.pocketagent.contracts.Stage
import dev.pocketagent.contracts.TargetDigests
import dev.pocketagent.contracts.WindowType

/** A refusal produced by the gate before any side effect. */
internal data class GateRefusal(
    val result: ActionResult,
    val stage: Stage,
)

/** What the gate did for one request. */
internal data class GateOutcome(
    val result: ActionResult,
    val dispatched: Boolean,
    val refusal: GateRefusal? = null,
)

/**
 * The only path from an [ActionRequest] to [InputBackend].
 *
 * Order of checks: stopped → own-UI target → deadline → approval epoch →
 * single-consumption/TTL/digests. Only after all pass does it:
 * 1. claim the in-flight slot in [StopController] (closing the stop/dispatch race),
 * 2. append `dispatched` to the journal (write-ahead),
 * 3. call the input backend.
 *
 * Test-only [Mutations] disable individual checks; production must leave them off.
 */
internal class DispatchGate(
    private val config: EngineConfig,
    private val clock: Clock,
    private val journal: JournalWriter,
    private val stopController: StopController,
    private val tokens: ApprovalTokenStore,
    private val mutations: Mutations,
    private val inputBackend: InputBackend,
) {
    fun isOwnUi(request: ActionRequest): Boolean {
        val target = request.target
        return target.pkg == config.ownPackage ||
            target.windowType == WindowType.ACCESSIBILITY_OVERLAY ||
            target.windowType == WindowType.SYSTEM
    }

    /** Side-effect-free checks used before an approval is even requested. */
    fun precheck(request: ActionRequest): GateRefusal? {
        if (stopBlocks()) {
            return GateRefusal(refuse("stopped"), Stage.STOPPED)
        }
        if (isOwnUi(request)) {
            return GateRefusal(refuse("own_ui"), Stage.REJECTED)
        }
        if (request.deadline > 0L && clock.now() > request.deadline) {
            return GateRefusal(refuse("deadline_exceeded"), Stage.REJECTED)
        }
        return null
    }

    fun dispatch(
        request: ActionRequest,
        approval: Approval?,
        taskId: String,
        epoch: Long,
        confirmedEffectDigest: EffectDigest? = null,
    ): GateOutcome {
        precheck(request)?.let { return GateOutcome(it.result, dispatched = false, refusal = it) }

        if (approval != null) {
            if (!mutations.skipEpochCheck && approval.epoch != epoch) {
                val refusal = GateRefusal(refuse("epoch_mismatch"), Stage.REJECTED)
                return GateOutcome(refusal.result, dispatched = false, refusal = refusal)
            }
            val decision = tokens.consume(
                approval = approval,
                now = clock.now(),
                epoch = epoch,
                targetDigest = TargetDigests.compute(request.target),
                effectDigest = confirmedEffectDigest ?: approval.effectDigest,
                skipEpochCheck = mutations.skipEpochCheck,
            )
            if (decision is TokenDecision.Rejected) {
                val stage = if (decision.reason == "expired") Stage.EXPIRED else Stage.REJECTED
                val refusal = GateRefusal(refuse(decision.reason), stage)
                return GateOutcome(refusal.result, dispatched = false, refusal = refusal)
            }
        }

        if (!stopController.beginDispatch(allowWhileStopped = mutations.skipStopCheck)) {
            val refusal = GateRefusal(refuse("stopped"), Stage.STOPPED)
            return GateOutcome(refusal.result, dispatched = false, refusal = refusal)
        }
        journal.record(
            taskId = taskId,
            actionId = request.actionId,
            stage = Stage.DISPATCHED,
            detail = buildMap {
                put("approvalId", approval?.approvalId ?: "none")
                put("targetPkg", request.target.pkg)
                put("targetRef", request.target.ref)
                if (approval != null) {
                    put("recipient", approval.effectDigest.recipient)
                    put("body", approval.effectDigest.body)
                }
            },
        )
        val result = try {
            inputBackend.dispatch(request)
        } finally {
            stopController.endDispatch()
        }
        return GateOutcome(result, dispatched = true)
    }

    private fun stopBlocks(): Boolean = stopController.isStopped() && !mutations.skipStopCheck

    private fun refuse(reason: String): ActionResult = ActionResult(ActionStatus.NOT_DISPATCHED, reason)
}
