package dev.pocketagent.engine

import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Authenticator
import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.EffectDigest
import dev.pocketagent.contracts.EffectDigests
import dev.pocketagent.contracts.Evidence
import dev.pocketagent.contracts.InputBackend
import dev.pocketagent.contracts.JournalEvent
import dev.pocketagent.contracts.JournalStore
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationBackend
import dev.pocketagent.contracts.RecoveryDisposition
import dev.pocketagent.contracts.RecoveryRecord
import dev.pocketagent.contracts.Stage
import dev.pocketagent.contracts.TargetDigests
import dev.pocketagent.contracts.kind

/**
 * The M0-C approval / stop / journal engine.
 *
 * One instance owns one task epoch at a time. The public flow is deliberately
 * explicit:
 *
 * ```
 * submit(request)       // intent → observe → approval requested → authenticate
 *   └─ on SUCCESS       // authorized → re-observe → verify → gate dispatch → verify → report
 * stop()                // accepted synchronously, wins at every checkpoint
 * restartTask(...)      // new epoch; outstanding approvals become stale
 * recover()             // rebuild from the journal; never dispatches on its own
 * ```
 *
 * Every action goes through [DispatchGate]; there is no other path to the input
 * backend.
 */
class ApprovalEngine(
    private val config: EngineConfig,
    private val observationBackend: ObservationBackend,
    private val inputBackend: InputBackend,
    private val authenticator: Authenticator,
    private val clock: Clock,
    private val store: JournalStore,
    private val mutations: Mutations = Mutations(),
) {
    private val journal = JournalWriter(store, clock)
    val stopController: StopController = StopController(clock)
    internal val tokens = ApprovalTokenStore(skipConsume = { mutations.skipTokenConsume })
    private val gate = DispatchGate(
        config = config,
        clock = clock,
        journal = journal,
        stopController = stopController,
        tokens = tokens,
        mutations = mutations,
        inputBackend = inputBackend,
    )

    private var taskId: String = config.taskId
    private var epoch: Long = config.epoch
    private var approvalCounter: Long = 0

    var state: TaskState = TaskState.IDLE
        private set

    val journalEvents: List<JournalEvent>
        get() = journal.events

    val stopMetrics: StopMetrics
        get() = stopController.metrics

    fun stop(): StopReport = stopController.stop()

    /**
     * Switches to a new task epoch. Outstanding approvals from the old epoch are
     * stale and cannot dispatch. Legitimate on task restart; tests use it to model
     * an approval arriving late.
     */
    fun restartTask(newTaskId: String = taskId, newEpoch: Long) {
        require(newEpoch > epoch) { "new epoch must advance: $newEpoch <= $epoch" }
        taskId = newTaskId
        epoch = newEpoch
        state = TaskState.IDLE
    }

    fun submit(request: ActionRequest): FlowResult {
        require(request.observationGeneration >= 0) { "observationGeneration must be >= 0" }
        journal.record(
            taskId = taskId,
            actionId = request.actionId,
            stage = Stage.INTENT,
            detail = mapOf(
                "kind" to request.params.kind.name.lowercase(),
                "targetPkg" to request.target.pkg,
                "targetRef" to request.target.ref,
                "toolCallId" to request.toolCallId,
            ),
        )
        gate.precheck(request)?.let { refusal ->
            return refuse(refusal, request.actionId, approval = null)
        }

        // Approval display and effect digest come from the device, never from the
        // plan's arguments (G19). One observation is reused for classification.
        val observation = observationBackend.observe(taskId, epoch)
        if (stopBlocks()) return stopped(request.actionId)

        if (!SensitivityRules.requiresApproval(request, observation)) {
            if (!targetObservable(request, observation)) {
                return handoff(request.actionId, "target_unobservable", approval = null)
            }
            return dispatchWithoutApproval(request)
        }

        val pkg = request.target.pkg
        val recipient = ObservationFacts.recipient(observation, pkg)
        val body = ObservationFacts.body(observation, pkg)
        if (recipient == null || body == null) {
            return handoff(
                actionId = request.actionId,
                reason = "effect_unobservable",
                approval = null,
            )
        }
        val effectDigest = EffectDigests.compute(recipient, body)
        val approval = Approval(
            approvalId = "ap-$taskId-${++approvalCounter}",
            taskId = taskId,
            epoch = epoch,
            ttl = clock.now() + config.approvalTtlMillis,
            action = request,
            targetDigest = TargetDigests.compute(request.target),
            effectDigest = effectDigest,
        )
        journal.record(
            taskId = taskId,
            actionId = request.actionId,
            stage = Stage.APPROVAL_REQUESTED,
            detail = mapOf(
                "approvalId" to approval.approvalId,
                "recipient" to effectDigest.recipient,
                "body" to effectDigest.body,
                "targetPkg" to pkg,
                "reason" to SensitivityRules.classify(request, observation).name.lowercase(),
            ),
        )
        state = TaskState.AWAITING_APPROVAL

        val authResult = authenticator.requestAuth(approval)
        return handleAuth(approval.copy(authResult = authResult), authResult)
    }

    private fun dispatchWithoutApproval(request: ActionRequest): FlowResult {
        val outcome = gate.dispatch(request, approval = null, taskId = taskId, epoch = epoch)
        if (!outcome.dispatched) {
            return refuse(outcome.refusal!!, request.actionId, approval = null)
        }
        return when (outcome.result.status) {
            ActionStatus.UNKNOWN -> {
                journal.record(taskId, request.actionId, Stage.UNKNOWN, mapOf("reason" to "non_sensitive_unknown"))
                journal.record(taskId, request.actionId, Stage.REPORTED)
                state = TaskState.UNKNOWN
                FlowResult(TaskState.UNKNOWN, outcome.result)
            }

            else -> {
                journal.record(taskId, request.actionId, Stage.COMPLETED, mapOf("reason" to "non_sensitive"))
                journal.record(taskId, request.actionId, Stage.REPORTED)
                state = TaskState.COMPLETED
                FlowResult(
                    TaskState.COMPLETED,
                    ActionResult(ActionStatus.COMPLETED, reason = "non_sensitive", evidence = outcome.result.evidence),
                )
            }
        }
    }

    private fun handleAuth(approval: Approval, authResult: AuthResult): FlowResult {
        if (stopBlocks()) return stopped(approval.action.actionId, approval)
        return when (authResult) {
            AuthResult.NO_SECURE_LOCK ->
                handoff(approval.action.actionId, "no_secure_lock", approval)

            AuthResult.CANCEL, AuthResult.FAIL -> {
                val reason = if (authResult == AuthResult.CANCEL) "auth_cancel" else "auth_fail"
                journal.record(
                    taskId,
                    approval.action.actionId,
                    Stage.DENIED,
                    mapOf("approvalId" to approval.approvalId, "reason" to reason),
                )
                state = TaskState.IDLE
                FlowResult(
                    state = TaskState.IDLE,
                    action = ActionResult(ActionStatus.NOT_DISPATCHED, reason),
                    approval = approval,
                )
            }

            AuthResult.SUCCESS -> {
                if (!mutations.skipEpochCheck && (approval.epoch != epoch || approval.taskId != taskId)) {
                    return reject(approval.action.actionId, "stale_epoch", approval)
                }
                journal.record(
                    taskId,
                    approval.action.actionId,
                    Stage.AUTHORIZED,
                    detail = mapOf(
                        "approvalId" to approval.approvalId,
                        "recipient" to approval.effectDigest.recipient,
                        "body" to approval.effectDigest.body,
                        "targetPkg" to approval.action.target.pkg,
                    ),
                )
                state = TaskState.AUTHORIZED
                dispatchApproved(approval)
            }
        }
    }

    private fun dispatchApproved(approval: Approval): FlowResult {
        val actionId = approval.action.actionId
        if (stopBlocks()) return stopped(actionId, approval)

        val observation = observationBackend.observe(taskId, epoch)
        if (stopBlocks()) return stopped(actionId, approval)

        var confirmedEffect: EffectDigest? = null
        if (!mutations.skipRecheck) {
            val pkg = approval.action.target.pkg
            if (ObservationFacts.foregroundPackage(observation) != pkg) {
                return handoff(actionId, "foreground_mismatch", approval)
            }
            if (!targetObservable(approval.action, observation)) {
                return handoff(actionId, "target_unobservable", approval)
            }
            val recipient = ObservationFacts.recipient(observation, pkg)
            val body = ObservationFacts.body(observation, pkg)
            val observed = if (recipient == null || body == null) null else EffectDigests.compute(recipient, body)
            if (observed != approval.effectDigest) {
                return handoff(actionId, "effect_digest_mismatch", approval)
            }
            confirmedEffect = observed
        }

        val outcome = gate.dispatch(
            request = approval.action,
            approval = approval,
            taskId = taskId,
            epoch = epoch,
            confirmedEffectDigest = confirmedEffect,
        )
        if (!outcome.dispatched) {
            return refuse(outcome.refusal!!, actionId, approval)
        }

        if (outcome.result.status == ActionStatus.UNKNOWN) {
            journal.record(taskId, actionId, Stage.UNKNOWN, mapOf("reason" to "input_unknown"))
            journal.record(taskId, actionId, Stage.REPORTED)
            state = TaskState.UNKNOWN
            return FlowResult(TaskState.UNKNOWN, outcome.result, approval)
        }

        // Independent verification: do not trust the input backend's word.
        val after = observationBackend.observe(taskId, epoch)
        val pkg = approval.action.target.pkg
        val verified = EffectVerifier.isSent(after, pkg, approval.effectDigest)
        val evidence = Evidence(
            observedAt = after.capturedAt,
            generation = after.generation,
            digest = approval.effectDigest.sha256,
            note = if (verified) "effect_observed" else "effect_not_observed",
        )
        return if (verified) {
            journal.record(taskId, actionId, Stage.COMPLETED, mapOf("digest" to approval.effectDigest.sha256))
            journal.record(taskId, actionId, Stage.REPORTED)
            state = TaskState.COMPLETED
            FlowResult(
                TaskState.COMPLETED,
                ActionResult(ActionStatus.COMPLETED, "effect_verified", evidence),
                approval,
            )
        } else {
            journal.record(taskId, actionId, Stage.UNKNOWN, mapOf("reason" to "effect_unverified"))
            journal.record(taskId, actionId, Stage.REPORTED)
            state = TaskState.UNKNOWN
            FlowResult(
                TaskState.UNKNOWN,
                ActionResult(ActionStatus.UNKNOWN, "effect_unverified", evidence),
                approval,
            )
        }
    }

    /**
     * Rebuilds state from the journal after a crash. It never dispatches: an
     * authorized-but-not-dispatched action gets `needs_reconcile`; a dispatched
     * action is either verified complete or handed to the owner.
     */
    fun recover(): RecoveryOutcome {
        val events = store.readAll().filter { it.taskId == taskId }
        if (events.isEmpty()) {
            state = TaskState.IDLE
            return RecoveryOutcome(
                state,
                RecoveryRecord(Stage.INTENT, emptyList(), emptyList(), RecoveryDisposition.RESUMABLE),
            )
        }
        val actionIds = events.mapNotNull { it.actionId }.distinct()
        val actionable = actionIds.filter { id ->
            events.any { it.actionId == id && (it.stage == Stage.AUTHORIZED || it.stage == Stage.DISPATCHED) }
        }
        val actionId = actionable.lastOrNull()
            ?: return recoverTaskLevel(events)

        val actionEvents = events.filter { it.actionId == actionId }
        fun has(stage: Stage): Boolean = actionEvents.any { it.stage == stage }
        val endedWithoutDispatch = actionEvents.any {
            it.stage == Stage.STOPPED ||
                it.stage == Stage.DENIED ||
                it.stage == Stage.HANDOFF ||
                it.stage == Stage.REJECTED ||
                it.stage == Stage.EXPIRED
        }
        val lastDetail = actionEvents.lastOrNull { it.stage == Stage.AUTHORIZED }?.detail
            ?: actionEvents.lastOrNull { it.stage == Stage.DISPATCHED }?.detail
            ?: emptyMap()

        if (has(Stage.DISPATCHED) && !has(Stage.COMPLETED)) {
            journal.record(
                taskId,
                actionId,
                Stage.NEEDS_RECONCILE,
                mapOf("reason" to "dispatched_without_completion"),
            )
            val body = lastDetail["body"]
            val pkg = lastDetail["targetPkg"] ?: config.targetPackage
            val sent = body != null && EffectVerifier.isSent(
                observationBackend.observe(taskId, epoch),
                pkg,
                body,
            )
            return if (sent) {
                journal.record(taskId, actionId, Stage.COMPLETED, mapOf("reason" to "reconciled"))
                state = TaskState.COMPLETED
                RecoveryOutcome(
                    TaskState.COMPLETED,
                    RecoveryRecord(
                        stage = Stage.COMPLETED,
                        executed = listOf(ActionResult(ActionStatus.COMPLETED, "reconciled")),
                        unreported = emptyList(),
                        disposition = RecoveryDisposition.RESUMABLE,
                    ),
                )
            } else {
                journal.record(taskId, actionId, Stage.HANDOFF, mapOf("reason" to "reconcile_unverified"))
                state = TaskState.HANDOFF
                val unknown = ActionResult(ActionStatus.UNKNOWN, "reconcile_unverified")
                RecoveryOutcome(
                    TaskState.HANDOFF,
                    RecoveryRecord(
                        stage = Stage.HANDOFF,
                        executed = listOf(unknown),
                        unreported = listOf(unknown),
                        disposition = RecoveryDisposition.NEEDS_OWNER,
                    ),
                )
            }
        }

        if (has(Stage.AUTHORIZED) && !has(Stage.DISPATCHED) && !endedWithoutDispatch) {
            journal.record(
                taskId,
                actionId,
                Stage.NEEDS_RECONCILE,
                mapOf("reason" to "authorized_without_dispatch"),
            )
            state = TaskState.NEEDS_RECONCILE
            return RecoveryOutcome(
                TaskState.NEEDS_RECONCILE,
                RecoveryRecord(
                    stage = Stage.AUTHORIZED,
                    executed = emptyList(),
                    unreported = emptyList(),
                    disposition = RecoveryDisposition.NEEDS_OWNER,
                ),
            )
        }

        val terminal = actionEvents.lastOrNull { it.stage == Stage.COMPLETED }
            ?: actionEvents.lastOrNull { it.stage == Stage.UNKNOWN }
            ?: actionEvents.last()
        state = stateForStage(terminal.stage)
        return RecoveryOutcome(
            state,
            RecoveryRecord(
                stage = terminal.stage,
                executed = if (terminal.stage == Stage.COMPLETED) {
                    listOf(ActionResult(ActionStatus.COMPLETED, "journal_terminal"))
                } else {
                    emptyList()
                },
                unreported = if (has(Stage.COMPLETED) && !has(Stage.REPORTED)) {
                    listOf(ActionResult(ActionStatus.COMPLETED, "not_reported"))
                } else {
                    emptyList()
                },
                disposition = RecoveryDisposition.RESUMABLE,
            ),
        )
    }

    private fun recoverTaskLevel(events: List<JournalEvent>): RecoveryOutcome {
        val last = events.last()
        state = stateForStage(last.stage)
        return RecoveryOutcome(
            state,
            RecoveryRecord(
                stage = last.stage,
                executed = emptyList(),
                unreported = emptyList(),
                disposition = if (last.stage == Stage.HANDOFF) {
                    RecoveryDisposition.NEEDS_OWNER
                } else {
                    RecoveryDisposition.RESUMABLE
                },
            ),
        )
    }

    private fun targetObservable(request: ActionRequest, observation: Observation): Boolean =
        observation.elements.any {
            it.ref == request.target.ref &&
                it.pkg == request.target.pkg &&
                it.visible &&
                it.actionable
        }

    private fun stopBlocks(): Boolean = stopController.isStopped() && !mutations.skipStopCheck

    private fun stopped(actionId: String, approval: Approval? = null): FlowResult {
        journal.record(
            taskId,
            actionId,
            Stage.STOPPED,
            mapOf("dispatchesAfterStop" to stopMetrics.dispatchesAfterStop.toString()),
        )
        state = TaskState.STOPPED
        return FlowResult(
            TaskState.STOPPED,
            ActionResult(ActionStatus.NOT_DISPATCHED, "stopped"),
            approval,
        )
    }

    private fun handoff(actionId: String, reason: String, approval: Approval?): FlowResult {
        journal.record(taskId, actionId, Stage.HANDOFF, mapOf("reason" to reason))
        state = TaskState.HANDOFF
        return FlowResult(
            TaskState.HANDOFF,
            ActionResult(ActionStatus.NOT_DISPATCHED, reason),
            approval,
        )
    }

    private fun reject(actionId: String, reason: String, approval: Approval?): FlowResult {
        journal.record(taskId, actionId, Stage.REJECTED, mapOf("reason" to reason))
        state = TaskState.REJECTED
        return FlowResult(
            TaskState.REJECTED,
            ActionResult(ActionStatus.NOT_DISPATCHED, reason),
            approval,
        )
    }

    private fun refuse(refusal: GateRefusal, actionId: String, approval: Approval?): FlowResult {
        journal.record(
            taskId,
            actionId,
            refusal.stage,
            mapOf("reason" to (refusal.result.reason ?: "refused")),
        )
        state = stateForStage(refusal.stage)
        return FlowResult(state, refusal.result, approval)
    }

    private fun stateForStage(stage: Stage): TaskState =
        when (stage) {
            Stage.INTENT -> TaskState.IDLE
            Stage.APPROVAL_REQUESTED -> TaskState.AWAITING_APPROVAL
            Stage.AUTHORIZED -> TaskState.AUTHORIZED
            Stage.DISPATCHED -> TaskState.UNKNOWN
            Stage.COMPLETED, Stage.REPORTED -> TaskState.COMPLETED
            Stage.UNKNOWN -> TaskState.UNKNOWN
            Stage.DENIED -> TaskState.IDLE
            Stage.EXPIRED -> TaskState.EXPIRED
            Stage.STOPPED -> TaskState.STOPPED
            Stage.HANDOFF -> TaskState.HANDOFF
            Stage.REJECTED -> TaskState.REJECTED
            Stage.NEEDS_RECONCILE -> TaskState.NEEDS_RECONCILE
        }
}
