package dev.pocketagent.engine

import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.EffectDigest
import dev.pocketagent.contracts.InputBackend
import dev.pocketagent.contracts.InputPolicy
import dev.pocketagent.contracts.InputCommit
import dev.pocketagent.contracts.InputPreparationResult
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Stage
import dev.pocketagent.contracts.TargetDigest
import dev.pocketagent.contracts.WindowType

data class TaskOwnership(val taskId: String, val epoch: Long)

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
    data class Ok(val observation: Observation) : EnqueueRevalidation

    data class Cancel(val result: ActionResult, val stage: Stage) : EnqueueRevalidation
}

/**
 * Sole path to physical input.
 *
 * Preparation and final observation happen without the admission lock. The lock
 * covers only cheap live-owner/stop/expiry checks and the physical enqueue; the
 * acknowledgement wait happens after release. Thus a stop posted on the same
 * main thread an observation/ack needs cannot deadlock, while a stop that races
 * the enqueue still waits for that tiny critical section to finish.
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
        capturedOwner: TaskOwnership,
        liveOwner: () -> TaskOwnership,
        sensitive: Boolean,
        expectedTargetDigest: TargetDigest?,
        expectedEffectDigest: EffectDigest?,
        preBubbleCount: Int,
        observedGeneration: Long,
        observedIncarnation: String = "default",
        fallbackObservation: Observation,
        latestGeneration: () -> Long? = { null },
        revalidate: (() -> EnqueueRevalidation)? = null,
        finalCheck: ((Observation) -> EnqueueRevalidation)? = null,
    ): GateOutcome {
        precheck(request)?.let { return GateOutcome(it.result, dispatched = false, refusal = it) }

        if (approval != null) {
            if (!mutations.skipEpochCheck &&
                (approval.epoch != capturedOwner.epoch || approval.taskId != capturedOwner.taskId)
            ) {
                val refusal = GateRefusal(refuse("epoch_mismatch"), Stage.REJECTED)
                return GateOutcome(refusal.result, dispatched = false, refusal = refusal)
            }
            val decision = tokens.consume(
                approval = approval,
                nowWall = clock.now(),
                nowElapsed = clock.elapsedRealtime(),
                epoch = capturedOwner.epoch,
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
                taskId = capturedOwner.taskId,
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

            var validationObservation = fallbackObservation

            if (mutations.validateBeforePreparation && !mutations.skipEnqueueRevalidate) {
                when (val verdict = requestedVerdict(revalidate, approval, fallbackObservation)) {
                    is EnqueueRevalidation.Ok -> validationObservation = verdict.observation
                    is EnqueueRevalidation.Cancel -> return cancelled(verdict)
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
                return GateOutcome(prepared.result, dispatched = false, refusal = refusal)
            }
            var preparation = (prepared as InputPreparationResult.Ready).preparation

            hooks.beforeEnqueue(capturedOwner.taskId, request.actionId)

            val bypassValidation = mutations.skipEnqueueRevalidate
            if (!bypassValidation) {
                if (!mutations.skipRecheck && stopBlocks()) {
                    return GateOutcome(refuse("stopped"), dispatched = false, refusal = GateRefusal(refuse("stopped"), Stage.STOPPED))
                }
                if (!mutations.validateBeforePreparation) {
                    when (val verdict = requestedVerdict(revalidate, approval, validationObservation)) {
                        is EnqueueRevalidation.Ok -> validationObservation = verdict.observation
                        is EnqueueRevalidation.Cancel -> return cancelled(verdict)
                    }
                }
            }

            val finalOutcome = stopController.withCommitLock {
                if (!bypassValidation) {
                    if (!mutations.skipRecheck && stopBlocks()) {
                        return@withCommitLock FinalOutcome.Refuse(
                            GateOutcome(
                                refuse("stopped"),
                                dispatched = false,
                                refusal = GateRefusal(refuse("stopped"), Stage.STOPPED),
                            ),
                        )
                    }
                    if (approval != null && !mutations.wallClockExpiry &&
                        approval.isExpired(clock.elapsedRealtime())
                    ) {
                        return@withCommitLock FinalOutcome.Refuse(
                            GateOutcome(refuse("expired"), false, GateRefusal(refuse("expired"), Stage.EXPIRED)),
                        )
                    }
                    if (approval != null && mutations.wallClockExpiry && clock.now() > approval.ttl) {
                        return@withCommitLock FinalOutcome.Refuse(
                            GateOutcome(refuse("expired"), false, GateRefusal(refuse("expired"), Stage.EXPIRED)),
                        )
                    }
                    if (!mutations.capturedEpoch) {
                        val live = liveOwner()
                        if (approval != null && (approval.taskId != live.taskId || approval.epoch != live.epoch)) {
                            return@withCommitLock FinalOutcome.Refuse(
                                GateOutcome(refuse("owner_changed"), false, GateRefusal(refuse("owner_changed"), Stage.REJECTED)),
                            )
                        }
                        if (approval == null &&
                            (capturedOwner.taskId != live.taskId || capturedOwner.epoch != live.epoch)
                        ) {
                            return@withCommitLock FinalOutcome.Refuse(
                                GateOutcome(refuse("owner_changed"), false, GateRefusal(refuse("owner_changed"), Stage.REJECTED)),
                            )
                        }
                    }
                    val latest = latestGeneration()
                    if (latest != null && latest != validationObservation.generation) {
                        return@withCommitLock FinalOutcome.Refuse(
                            GateOutcome(
                                ActionResult(ActionStatus.UNKNOWN, "observation_superseded"),
                                false,
                                GateRefusal(
                                    ActionResult(ActionStatus.UNKNOWN, "observation_superseded"),
                                    Stage.NEEDS_RECONCILE,
                                ),
                            ),
                        )
                    }
                    if (finalCheck != null && !mutations.validateBeforePreparation) {
                        when (val verdict = finalCheck(validationObservation)) {
                            is EnqueueRevalidation.Cancel -> {
                                return@withCommitLock FinalOutcome.Refuse(cancelled(verdict))
                            }
                            is EnqueueRevalidation.Ok -> Unit
                        }
                    }
                    if (!mutations.cachedPrepCoordinates) {
                        val rebound = inputBackend.rebind(preparation, validationObservation) {
                            !mutations.skipEnqueueRevalidate && stopBlocks()
                        }
                        if (rebound is InputPreparationResult.Failed) {
                            val stage = if (stopBlocks()) Stage.STOPPED else Stage.NEEDS_RECONCILE
                            val refusal = GateRefusal(rebound.result, stage)
                            return@withCommitLock FinalOutcome.Refuse(
                                GateOutcome(rebound.result, dispatched = false, refusal = refusal),
                            )
                        }
                        preparation = (rebound as InputPreparationResult.Ready).preparation
                    }
                }
                val physicalGuard = {
                    bypassValidation ||
                        (!stopBlocks() &&
                            (approval == null || !approval.isExpired(clock.elapsedRealtime())) &&
                            (mutations.capturedEpoch ||
                                liveOwner().let { live ->
                                    approval == null ||
                                        (approval.taskId == live.taskId && approval.epoch == live.epoch)
                                }))
                }
                FinalOutcome.Commit(inputBackend.commit(preparation, policy, physicalGuard))
            }
            val commit = when (finalOutcome) {
                is FinalOutcome.Refuse -> return finalOutcome.outcome
                is FinalOutcome.Commit -> finalOutcome.commit
            }

            val result = commit.awaitResult()
            return GateOutcome(
                result = result,
                dispatched = result.status != ActionStatus.NOT_DISPATCHED,
                physicalEventAttempted = result.status != ActionStatus.NOT_DISPATCHED,
            )
        } finally {
            stopController.endDispatch()
        }
    }

    private sealed interface FinalOutcome {
        data class Commit(val commit: InputCommit) : FinalOutcome
        data class Refuse(val outcome: GateOutcome) : FinalOutcome
    }

    private fun requestedVerdict(
        revalidate: (() -> EnqueueRevalidation)?,
        approval: Approval?,
        fallback: Observation,
    ): EnqueueRevalidation {
        if (revalidate != null) return revalidate()
        return if (approval == null && !mutations.nullRevalidateForSafe) {
            EnqueueRevalidation.Cancel(
                ActionResult(ActionStatus.UNKNOWN, "missing_commit_revalidation"),
                Stage.NEEDS_RECONCILE,
            )
        } else {
            EnqueueRevalidation.Ok(fallback)
        }
    }

    private fun cancelled(verdict: EnqueueRevalidation.Cancel): GateOutcome {
        val refusal = GateRefusal(verdict.result, verdict.stage)
        return GateOutcome(verdict.result, dispatched = false, refusal = refusal)
    }

    private fun commitRefusal(approval: Approval?, stop: Boolean, expired: Boolean): GateOutcome {
        val refusal = when {
            stop -> GateRefusal(refuse("stopped"), Stage.STOPPED)
            expired -> GateRefusal(refuse("expired"), Stage.EXPIRED)
            approval != null -> GateRefusal(refuse("owner_changed"), Stage.REJECTED)
            else -> GateRefusal(refuse("owner_changed"), Stage.REJECTED)
        }
        return GateOutcome(refusal.result, dispatched = false, refusal = refusal)
    }

    private fun stopBlocks(): Boolean = stopController.isStopped() && !mutations.skipStopCheck

    private fun refuse(reason: String): ActionResult = ActionResult(ActionStatus.NOT_DISPATCHED, reason)
}
