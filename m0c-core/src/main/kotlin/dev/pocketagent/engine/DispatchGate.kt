package dev.pocketagent.engine

import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.EffectDigest
import dev.pocketagent.contracts.InputBackend
import dev.pocketagent.contracts.InputPolicy
import dev.pocketagent.contracts.InputPreparationResult
import dev.pocketagent.contracts.Stage
import dev.pocketagent.contracts.TargetDigest
import dev.pocketagent.contracts.WindowType

internal data class GateRefusal(
    val result: ActionResult,
    val stage: Stage,
)

internal data class GateOutcome(
    val result: ActionResult,
    val dispatched: Boolean,
    val refusal: GateRefusal? = null,
    val physicalEventAttempted: Boolean = false,
)

internal sealed interface EnqueueRevalidation {
    data object Ok : EnqueueRevalidation

    data class Cancel(val result: ActionResult, val stage: Stage) : EnqueueRevalidation
}

/**
 * The only path from an [ActionRequest] to physical input.
 *
 * Sequence for a sensitive action:
 * journal `dispatched` → backend preparation (no effectful input; cancellable)
 * → test barrier → ONE serialized commit that revalidates effect/task/epoch/
 * stop/monotonic expiry and then injects exactly once. The stop latch is
 * published before [StopController.withCommitLock] waits for an in-flight
 * commit, so [StopController.stop] cannot return while a preventable input is
 * still queued later.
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
        observedIncarnation: String = "default",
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

        val policy = InputPolicy(allowReinjectOnMissingAck = mutations.allowReinjectOnMissingAck)
        try {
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
                    put("incarnation", observedIncarnation)
                    if (approval != null) {
                        put("recipient", approval.effectDigest.recipient)
                        put("body", approval.effectDigest.body)
                        put("effectDigest", approval.effectDigest.sha256)
                    }
                },
            )

            // Old-bug mutation: validate before the backend's preparation, not at commit.
            if (mutations.validateBeforePreparation && !mutations.skipEnqueueRevalidate) {
                when (val verdict = revalidate?.invoke()) {
                    is EnqueueRevalidation.Cancel -> {
                        val refusal = GateRefusal(verdict.result, verdict.stage)
                        return GateOutcome(refusal.result, dispatched = false, refusal = refusal)
                    }
                    EnqueueRevalidation.Ok, null -> Unit
                }
            }

            val prepared = inputBackend.prepare(
                request = request,
                sensitive = sensitive,
                policy = policy,
                cancelled = { stopBlocks() },
            )
            if (prepared is InputPreparationResult.Failed) {
                val stage = if (stopBlocks()) Stage.STOPPED else Stage.HANDOFF
                val refusal = GateRefusal(prepared.result, stage)
                return GateOutcome(refusal.result, dispatched = false, refusal = refusal)
            }
            val preparation = (prepared as InputPreparationResult.Ready).preparation

            hooks.beforeEnqueue(taskId, request.actionId)

            if (!mutations.skipEnqueueRevalidate && !mutations.skipRecheck && stopBlocks()) {
                val refusal = GateRefusal(refuse("stopped"), Stage.STOPPED)
                return GateOutcome(refusal.result, dispatched = false, refusal = refusal)
            }

            val outcome = stopController.withCommitLock {
                val bypassValidation = mutations.skipEnqueueRevalidate
                if (!bypassValidation) {
                    if (!mutations.skipRecheck && stopBlocks()) {
                        return@withCommitLock GateOutcome(
                            refuse("stopped"),
                            dispatched = false,
                            refusal = GateRefusal(refuse("stopped"), Stage.STOPPED),
                        )
                    }
                    if (approval != null && !mutations.wallClockExpiry &&
                        approval.isExpired(clock.elapsedRealtime())
                    ) {
                        val refusal = GateRefusal(refuse("expired"), Stage.EXPIRED)
                        return@withCommitLock GateOutcome(refusal.result, dispatched = false, refusal = refusal)
                    }
                    if (approval != null && mutations.wallClockExpiry && clock.now() > approval.ttl) {
                        val refusal = GateRefusal(refuse("expired"), Stage.EXPIRED)
                        return@withCommitLock GateOutcome(refusal.result, dispatched = false, refusal = refusal)
                    }
                    if (approval != null && !mutations.skipEpochCheck &&
                        (approval.epoch != epoch || approval.taskId != taskId)
                    ) {
                        val refusal = GateRefusal(refuse("epoch_mismatch"), Stage.REJECTED)
                        return@withCommitLock GateOutcome(refusal.result, dispatched = false, refusal = refusal)
                    }
                    if (!mutations.validateBeforePreparation) {
                        when (val verdict = revalidate?.invoke()) {
                            is EnqueueRevalidation.Cancel -> {
                                val refusal = GateRefusal(verdict.result, verdict.stage)
                                return@withCommitLock GateOutcome(
                                    refusal.result,
                                    dispatched = false,
                                    refusal = refusal,
                                )
                            }
                            EnqueueRevalidation.Ok, null -> Unit
                        }
                    }
                }
                val physicalGuard = {
                    bypassValidation ||
                        (!stopBlocks() && (approval == null ||
                            (!approval.isExpired(clock.elapsedRealtime()) &&
                                (approval.epoch == epoch || mutations.skipEpochCheck))))
                }
                val result = inputBackend.commit(preparation, policy, physicalGuard)
                GateOutcome(
                    result = result,
                    dispatched = result.status != ActionStatus.NOT_DISPATCHED,
                    physicalEventAttempted = result.status != ActionStatus.NOT_DISPATCHED,
                )
            }
            return outcome
        } finally {
            stopController.endDispatch()
        }
    }

    private fun stopBlocks(): Boolean = stopController.isStopped() && !mutations.skipStopCheck

    private fun refuse(reason: String): ActionResult = ActionResult(ActionStatus.NOT_DISPATCHED, reason)
}
