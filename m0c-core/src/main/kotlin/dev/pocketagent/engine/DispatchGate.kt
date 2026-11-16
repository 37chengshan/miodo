package dev.pocketagent.engine

import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.EffectDigest
import dev.pocketagent.contracts.InputBackend
import dev.pocketagent.contracts.InputPolicy
import dev.pocketagent.contracts.Stage
import dev.pocketagent.contracts.TargetDigest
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
    val physicalEventAttempted: Boolean = false,
)

/** Result of the last-moment revalidation at the physical enqueue boundary. */
internal sealed interface EnqueueRevalidation {
    data object Ok : EnqueueRevalidation

    data class Cancel(val result: ActionResult, val stage: Stage) : EnqueueRevalidation
}

/**
 * The only path from an [ActionRequest] to [InputBackend].
 *
 * For sensitive actions the commit boundary is the actual enqueue: after the
 * write-ahead `dispatched` journal line, an optional test hook runs, then a fresh
 * observation revalidates stop/epoch/target identity/effect digest. Only then may
 * the input backend inject. The backend also receives a last-moment stop guard.
 *
 * A sensitive action is injected at most once. If the backend's acknowledgement
 * is uncertain it returns UNKNOWN; the gate never retries.
 */
internal class DispatchGate(
    private val config: EngineConfig,
    private val clock: Clock,
    private val journal: JournalWriter,
    private val stopController: StopController,
    private val tokens: ApprovalTokenStore,
    private val mutations: Mutations,
    private val hooks: EngineHooks,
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
        if (stopBlocks()) return GateRefusal(refuse("stopped"), Stage.STOPPED)
        if (isOwnUi(request)) return GateRefusal(refuse("own_ui"), Stage.REJECTED)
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
        sensitive: Boolean,
        expectedTargetDigest: TargetDigest?,
        expectedEffectDigest: EffectDigest?,
        preBubbleCount: Int,
        observedGeneration: Long,
        revalidate: (() -> EnqueueRevalidation)? = null,
    ): GateOutcome {
        precheck(request)?.let { return GateOutcome(it.result, dispatched = false, refusal = it) }

        if (approval != null) {
            if (!mutations.skipEpochCheck && (approval.epoch != epoch || approval.taskId != taskId)) {
                val refusal = GateRefusal(refuse("epoch_mismatch"), Stage.REJECTED)
                return GateOutcome(refusal.result, dispatched = false, refusal = refusal)
            }
            val decision = tokens.consume(
                approval = approval,
                nowWall = clock.now(),
                nowElapsed = clock.elapsedRealtime(),
                epoch = epoch,
                targetDigest = expectedTargetDigest ?: approval.targetDigest,
                effectDigest = expectedEffectDigest ?: approval.effectDigest,
                skipEpochCheck = mutations.skipEpochCheck,
                useWallClockExpiry = mutations.wallClockExpiry,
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
                put("windowId", request.target.windowId.toString())
                put("preBubbleCount", preBubbleCount.toString())
                put("observedGeneration", observedGeneration.toString())
                if (approval != null) {
                    put("recipient", approval.effectDigest.recipient)
                    put("body", approval.effectDigest.body)
                    put("effectDigest", approval.effectDigest.sha256)
                }
            },
        )

        var physicalAttempted = false
        try {
            if (sensitive) {
                hooks.beforeEnqueue(taskId, request.actionId)
                if (!mutations.skipEnqueueRevalidate && !mutations.skipRecheck) {
                    when (val verdict = revalidate?.invoke()) {
                        is EnqueueRevalidation.Cancel -> {
                            val refusal = GateRefusal(verdict.result, verdict.stage)
                            return GateOutcome(refusal.result, dispatched = false, refusal = refusal)
                        }
                        EnqueueRevalidation.Ok, null -> Unit
                    }
                }
                if (!mutations.skipEnqueueRevalidate && !mutations.skipRecheck && stopBlocks()) {
                    val refusal = GateRefusal(refuse("stopped"), Stage.STOPPED)
                    return GateOutcome(refusal.result, dispatched = false, refusal = refusal)
                }
            }

            val result = inputBackend.dispatch(
                request = request,
                sensitive = sensitive,
                policy = InputPolicy(allowReinjectOnMissingAck = mutations.allowReinjectOnMissingAck),
                canEnqueue = {
                    !sensitive ||
                        mutations.skipStopCheck ||
                        mutations.skipEnqueueRevalidate ||
                        !stopController.isStopped()
                },
            )
            physicalAttempted = result.status != ActionStatus.NOT_DISPATCHED
            return GateOutcome(
                result = result,
                dispatched = result.status != ActionStatus.NOT_DISPATCHED,
                physicalEventAttempted = physicalAttempted,
            )
        } finally {
            stopController.endDispatch()
        }
    }

    private fun stopBlocks(): Boolean = stopController.isStopped() && !mutations.skipStopCheck

    private fun refuse(reason: String): ActionResult = ActionResult(ActionStatus.NOT_DISPATCHED, reason)
}
