package dev.pocketagent.engine

import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.EffectDigest
import dev.pocketagent.contracts.InputBackend
import dev.pocketagent.contracts.InputPolicy
import dev.pocketagent.contracts.InputCommit
import dev.pocketagent.contracts.InputPreparationResult
import dev.pocketagent.contracts.MAIN_DISPLAY_ID
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Stage
import dev.pocketagent.contracts.TargetDigest
import dev.pocketagent.contracts.WindowType
import java.util.concurrent.atomic.AtomicLong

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
    val validationObservation: Observation? = null,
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
    private val admissionHooks: AdmissionHooks = AdmissionHooks.NONE,
    private val latestContentVersion: () -> Long? = { null },
    private val serviceSession: () -> String = { "default" },
    private val serviceFlight: ServiceFlight = ServiceFlight(),
    private val isPixelTargetUnoccluded: (ActionRequest, Observation) -> Boolean =
        { req, obs -> hasClearForegroundWindow(req, obs) },
) {
    private val permitCounter = AtomicLong(0L)

    internal companion object {
        /** The hands-off path is a real binding too, so one comparison covers both worlds. */
        val MAIN_BINDING = dev.pocketagent.contracts.DisplayBinding(MAIN_DISPLAY_ID, "main", "main")

        /**
         * Pure-JVM main-display occlusion gate for pixel-targeted WeChat sends.
         *
         * [Observation.windows] is ordered bottom-to-top; on the main display, the target's non-owned
         * [WindowType.APPLICATION] window must match the request and sit above any blocking overlays
         * (`SYSTEM`, `ACCESSIBILITY_OVERLAY`, other `APPLICATION`). A [WindowType.INPUT_METHOD] window
         * above the app is allowed when it does not intersect the target pixel/element bounds (the
         * platform `HitTest.test` in `DeviceBackends` also verifies real IME bounds at commit).
         */
        internal fun hasClearForegroundWindow(request: ActionRequest, observation: Observation): Boolean {
            if (observation.displayId != request.target.displayId) return false
            if (observation.windows.isEmpty()) return false
            val fw = ObservationFacts.foregroundWindow(observation) ?: return false
            if (fw.pkg != request.target.pkg || fw.displayId != request.target.displayId || fw.ownedByUs) {
                return false
            }
            if (request.target.windowId > 0 && fw.windowId != request.target.windowId) return false
            val fwIndex = observation.windows.lastIndexOf(fw)
            if (fwIndex < 0) return false
            if (request.target.displayId == MAIN_DISPLAY_ID) {
                val pixel = request.params as? dev.pocketagent.contracts.ActionParams.TapAt
                val targetBounds = SensitivityRules.targetElement(request, observation)?.bounds
                for (i in (fwIndex + 1) until observation.windows.size) {
                    val above = observation.windows[i]
                    when (above.type) {
                        WindowType.SYSTEM,
                        WindowType.ACCESSIBILITY_OVERLAY,
                        WindowType.APPLICATION,
                        -> return false
                        WindowType.INPUT_METHOD -> {
                            val imeBounds = above.bounds ?: return false
                            val hitPixel = pixel != null &&
                                pixel.x >= imeBounds.left && pixel.x < imeBounds.right &&
                                pixel.y >= imeBounds.top && pixel.y < imeBounds.bottom
                            val hitElement = targetBounds != null && SensitivityRules.intersects(imeBounds, targetBounds)
                            if (hitPixel || hitElement) return false
                        }
                    }
                }
            }
            return true
        }
    }
    fun isOwnUi(request: ActionRequest): Boolean {
        val target = request.target
        // Whitelist: our own package is dispatchable only through the one whitelisted
        // target activity, and never through an overlay/system window.
        val ownPackageAllowed = target.pkg == config.ownPackage &&
            config.targetActivity != null &&
            target.activity == config.targetActivity
        return (target.pkg == config.ownPackage && !ownPackageAllowed) ||
            target.windowType == WindowType.ACCESSIBILITY_OVERLAY ||
            target.windowType == WindowType.SYSTEM
    }

    /** True when the action's target package is on the app blocklist (see [AppBlocklist]). */
    fun isBlockedApp(request: ActionRequest): Boolean = AppBlocklist.blocked(request.target.pkg)

    /** The binding behind [displayId] right now, or null (the main display is always "bound" to itself). */
    fun bindingFor(displayId: Int): dev.pocketagent.contracts.DisplayBinding? =
        if (displayId == MAIN_DISPLAY_ID) MAIN_BINDING else config.displayBindings.currentBinding(displayId)

    /** True for the main display, and for any other display a virtual-display backend is currently bound to. */
    fun isDisplayDispatchable(displayId: Int): Boolean = bindingFor(displayId) != null

    /**
     * @param approved the owner has answered this action's card. Its deadline was set before planning, and the
     *   owner's answer may take most of the authenticator's window, so an approved action is held to its
     *   approval's own TTL and to the revalidation below instead (11-22: Allow at ~85 s was refused as expired).
     */
    fun precheck(request: ActionRequest, approved: Boolean = false): GateRefusal? {
        if (stopBlocks()) return GateRefusal(refuse("stopped"), Stage.STOPPED)
        // S3: display 0 is always the hands-off path; any other display must have a bound VD backend behind it.
        if (!isDisplayDispatchable(request.target.displayId)) {
            return GateRefusal(refuse("display_not_bound"), Stage.REJECTED)
        }
        if (isOwnUi(request)) return GateRefusal(refuse("own_ui"), Stage.REJECTED)
        // App-blocklist: a bank, wallet or password manager is refused outright, whatever the action and whoever
        // approved it. Fail-closed: the refusal is the answer, there is no "temporary allow" (spec item 4).
        if (isBlockedApp(request)) return GateRefusal(refuse("blocked_app"), Stage.REJECTED)
        if (!approved && request.deadline > 0L && clock.now() > request.deadline) {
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
        precheck(request, approved = approval != null)?.let { return GateOutcome(it.result, dispatched = false, refusal = it) }

        // M11: an outward intent must never reach the input layer without the owner's word. The engine asks
        // before it dispatches one, so arriving here with no approval means a caller skipped that step — and this
        // is the last gate before a screen, so it refuses. Below `inputBackend.prepare` this line would be no
        // protection at all: preparing is already most of the way to the action.
        if (approval == null && (request.params as? dev.pocketagent.contracts.ActionParams.System)?.let {
                dev.pocketagent.sysintent.SystemIntents.need(it.intent)
            } == dev.pocketagent.sysintent.ApprovalNeed.OWNER_CARD
        ) {
            val refusal = GateRefusal(
                refuse(dev.pocketagent.sysintent.Refusal.NotApproved.wire),
                Stage.REJECTED,
            )
            return GateOutcome(refusal.result, dispatched = false, refusal = refusal)
        }

        // Defence in depth: even a valid approval cannot write into a credential field. The
        // engine refuses earlier, but the gate is the last place before physical input, and a
        // password must fail here too if the earlier check was ever bypassed.
        credentialRefusal(request, fallbackObservation)?.let { refusal ->
            journal.record(
                taskId = capturedOwner.taskId,
                actionId = request.actionId,
                stage = refusal.stage,
                detail = mapOf("reason" to "sensitive_field"),
            )
            return GateOutcome(refusal.result, dispatched = false, refusal = refusal)
        }

        // M08a: the approved draft and the screen's draft must still be the same person and the same words, and
        // the check happens **before the one-shot token is consumed**: a mismatch is a new card, never a spent
        // approval. Nothing is prepared for it either — `prepare` is where an input action is built.
        // The guard lives in the config: it is a property of the host, and the gate is built per engine.
        val sendIsAuthorised = config.sendGuard.isSend(request, fallbackObservation)
        if (sendIsAuthorised) {
            val fresh = when (val verdict = requestedVerdict(revalidate, approval, fallbackObservation)) {
                is EnqueueRevalidation.Ok -> verdict.observation
                is EnqueueRevalidation.Cancel -> return cancelled(verdict)
            }
            config.sendGuard.check(request, fresh, approval)?.let { problem ->
                val refusal = GateRefusal(refuse(problem.wire), Stage.REJECTED)
                return GateOutcome(refusal.result, dispatched = false, refusal = refusal)
            }
        }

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
                // B3: the ticket's own TTL ran out — the owner never answered in time. Keep the store's internal
                // "expired" word out of the model's vocabulary: one expiry code, shared with the owner-wait path.
                val stage = if (decision.reason == "expired") Stage.EXPIRED else Stage.REJECTED
                val reason = if (decision.reason == "expired") "approval_expired" else decision.reason
                val refusal = GateRefusal(refuse(reason), stage)
                return GateOutcome(refusal.result, dispatched = false, refusal = refusal)
            }
        }

        if (!stopController.beginDispatch(allowWhileStopped = mutations.skipStopCheck)) {
            val refusal = GateRefusal(refuse("stopped"), Stage.STOPPED)
            return GateOutcome(refusal.result, dispatched = false, refusal = refusal)
        }

        val pixel = request.params as? dev.pocketagent.contracts.ActionParams.TapAt
        val pixelTarget = SensitivityRules.targetElement(request, fallbackObservation)
        val isWeChatOcrPixel = sendIsAuthorised &&
            approval?.authResult == AuthResult.SUCCESS &&
            approval.isSend &&
            request.target.pkg == "com.tencent.mm" &&
            fallbackObservation.channel == "ocr" &&
            pixelTarget != null &&
            pixelTarget.ref.startsWith("ocr:") &&
            pixelTarget.displayId == request.target.displayId &&
            (request.target.windowId <= 0 || pixelTarget.windowId == request.target.windowId) &&
            pixel != null &&
            pixel.x >= pixelTarget.bounds.left &&
            pixel.x < pixelTarget.bounds.right &&
            pixel.y >= pixelTarget.bounds.top &&
            pixel.y < pixelTarget.bounds.bottom
        val mainDisplayAuthorized = request.target.displayId == MAIN_DISPLAY_ID &&
            approval != null &&
            approval.requiresHumanConfirmation &&
            config.sendGuard.requiresOwner(request, fallbackObservation) &&
            isPixelTargetUnoccluded(request, fallbackObservation)
        val approvedPixelSend = isWeChatOcrPixel &&
            (request.target.displayId > MAIN_DISPLAY_ID || mainDisplayAuthorized)
        val unlabeledTapAllowed = approval != null &&
            approval.contract is dev.pocketagent.contracts.ApprovalContract.GenericSensitiveAction &&
            !approval.isSend &&
            !approval.requiresHumanConfirmation &&
            (request.params is dev.pocketagent.contracts.ActionParams.Tap ||
                request.params is dev.pocketagent.contracts.ActionParams.TapAt) &&
            SensitivityRules.classify(request, fallbackObservation) == SensitivityReason.UNKNOWN
        val policy = InputPolicy(
            allowReinjectOnMissingAck = mutations.allowReinjectOnMissingAck,
            // Proven WeChat OCR send: allowed on bound virtual display, or on main display only when
            // strong owner confirmation and unoccluded foreground window both hold.
            approvedPixelSend = approvedPixelSend,
            unlabeledTapAllowed = unlabeledTapAllowed,
        )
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
                        put(
                            "contract",
                            when (approval.contract) {
                                dev.pocketagent.contracts.ApprovalContract.Send -> "send"
                                is dev.pocketagent.contracts.ApprovalContract.GenericSensitiveAction -> "generic_sensitive"
                                dev.pocketagent.contracts.ApprovalContract.SystemIntent -> "system_intent"
                            },
                        )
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

            admissionHooks.afterFinalObservation(capturedOwner.taskId, request.actionId)
            val permitId = "${serviceSession()}:${capturedOwner.taskId}:${capturedOwner.epoch}:" +
                "${request.actionId}:${permitCounter.incrementAndGet()}"
            var permitHeld = false
            try {
            val finalOutcome = stopController.withCommitLock {
                if (!serviceFlight.tryAcquire(permitId)) {
                    return@withCommitLock FinalOutcome.Refuse(
                        GateOutcome(
                            ActionResult(ActionStatus.NOT_DISPATCHED, "single_flight_busy"),
                            false,
                            GateRefusal(ActionResult(ActionStatus.NOT_DISPATCHED, "single_flight_busy"), Stage.NEEDS_RECONCILE),
                        ),
                    )
                }
                permitHeld = true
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
                        (clock.elapsedRealtime() >= approval.ttlElapsed)
                    ) {
                        return@withCommitLock FinalOutcome.Refuse(
                            GateOutcome(refuse("approval_expired"), false, GateRefusal(refuse("approval_expired"), Stage.EXPIRED)),
                        )
                    }
                    if (approval != null && mutations.wallClockExpiry && clock.now() >= approval.ttl) {
                        return@withCommitLock FinalOutcome.Refuse(
                            GateOutcome(refuse("approval_expired"), false, GateRefusal(refuse("approval_expired"), Stage.EXPIRED)),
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
                    val latestContent = latestContentVersion()
                    if (latestContent != null && latestContent != validationObservation.contentVersion) {
                        return@withCommitLock FinalOutcome.Refuse(
                            GateOutcome(
                                ActionResult(ActionStatus.UNKNOWN, "content_version_changed"),
                                false,
                                GateRefusal(
                                    ActionResult(ActionStatus.UNKNOWN, "content_version_changed"),
                                    Stage.NEEDS_RECONCILE,
                                ),
                            ),
                        )
                    }
                    if (approval != null && serviceSession() != approval.serviceSessionId) {
                        return@withCommitLock FinalOutcome.Refuse(
                            GateOutcome(
                                ActionResult(ActionStatus.UNKNOWN, "prior_session_ticket"),
                                false,
                                GateRefusal(ActionResult(ActionStatus.UNKNOWN, "prior_session_ticket"), Stage.REJECTED),
                            ),
                        )
                    }
                    if (!mutations.capturedEpoch) {
                        val live = liveOwner()
                        if (live.epoch < capturedOwner.epoch) {
                            return@withCommitLock FinalOutcome.Refuse(
                                GateOutcome(
                                    ActionResult(ActionStatus.NOT_DISPATCHED, "epoch_regressed"),
                                    false,
                                    GateRefusal(ActionResult(ActionStatus.NOT_DISPATCHED, "epoch_regressed"), Stage.REJECTED),
                                ),
                            )
                        }
                    }
                    if (finalCheck != null && !mutations.validateBeforePreparation) {
                        when (val verdict = finalCheck(validationObservation)) {
                            is EnqueueRevalidation.Cancel -> {
                                return@withCommitLock FinalOutcome.Refuse(cancelled(verdict))
                            }
                            is EnqueueRevalidation.Ok -> Unit
                        }
                    }
                    if (approvedPixelSend && request.target.displayId == MAIN_DISPLAY_ID &&
                        !isPixelTargetUnoccluded(request, validationObservation)
                    ) {
                        return@withCommitLock FinalOutcome.Refuse(
                            GateOutcome(
                                ActionResult(ActionStatus.NOT_DISPATCHED, "occluded_by_window"),
                                false,
                                GateRefusal(ActionResult(ActionStatus.NOT_DISPATCHED, "occluded_by_window"), Stage.HANDOFF),
                            ),
                        )
                    }
                    val genericContract = approval?.contract as? dev.pocketagent.contracts.ApprovalContract.GenericSensitiveAction
                    if (genericContract != null &&
                        ObservationFacts.isTargetWindowOccluded(
                            validationObservation,
                            request.target.pkg,
                            request.target.windowId,
                            genericContract.targetBounds,
                        )
                    ) {
                        return@withCommitLock FinalOutcome.Refuse(
                            GateOutcome(
                                ActionResult(ActionStatus.NOT_DISPATCHED, "occluded_by_window"),
                                false,
                                GateRefusal(ActionResult(ActionStatus.NOT_DISPATCHED, "occluded_by_window"), Stage.HANDOFF),
                            ),
                        )
                    }
                    if (!mutations.cachedPrepCoordinates) {
                        val rebound = inputBackend.rebind(preparation, validationObservation)
                        if (rebound is InputPreparationResult.Failed) {
                            val stage = if (stopBlocks()) Stage.STOPPED else Stage.NEEDS_RECONCILE
                            val refusal = GateRefusal(rebound.result, stage)
                            return@withCommitLock FinalOutcome.Refuse(
                                GateOutcome(rebound.result, dispatched = false, refusal = refusal),
                            )
                        }
                        preparation = (rebound as InputPreparationResult.Ready).preparation
                    }
                    // K01: a publisher during pure rebind must fence this attempt.
                    val postRebindGeneration = latestGeneration()
                    val postRebindContent = latestContentVersion()
                    if ((postRebindGeneration != null &&
                            postRebindGeneration != validationObservation.generation) ||
                        (postRebindContent != null &&
                            postRebindContent != validationObservation.contentVersion)
                    ) {
                        return@withCommitLock FinalOutcome.Refuse(
                            GateOutcome(
                                ActionResult(ActionStatus.UNKNOWN, "observation_published_during_rebind"),
                                false,
                                GateRefusal(
                                    ActionResult(ActionStatus.UNKNOWN, "observation_published_during_rebind"),
                                    Stage.NEEDS_RECONCILE,
                                ),
                            ),
                        )
                    }
                }
                val physicalGuard = {
                    bypassValidation ||
                        (!stopBlocks() &&
                            (approval == null || !(clock.elapsedRealtime() >= approval.ttlElapsed)) &&
                            (mutations.capturedEpoch ||
                                liveOwner().let { live ->
                                    approval == null ||
                                        (approval.taskId == live.taskId && approval.epoch == live.epoch)
                                }))
                }
                // Preparation/rebind can fail without submitting anything. Reserve only after those checks,
                // under the commit lock and immediately before physical input; a crash after this point still
                // leaves the durable "may have executed" record and never permits an automatic resend.
                if (sendIsAuthorised) {
                    config.sendGuard.onDispatchAuthorized(request, approval, validationObservation)?.let { problem ->
                        val refusal = GateRefusal(refuse(problem.wire), Stage.REJECTED)
                        return@withCommitLock FinalOutcome.Refuse(
                            GateOutcome(refusal.result, dispatched = false, refusal = refusal),
                        )
                    }
                }
                try {
                    FinalOutcome.Commit(inputBackend.commit(preparation, policy, physicalGuard))
                } catch (t: Throwable) {
                    // The outer permit finally releases the slot; keep UNKNOWN semantics.
                    FinalOutcome.Refuse(
                        GateOutcome(
                            ActionResult(ActionStatus.UNKNOWN, "commit_exception"),
                            dispatched = false,
                            refusal = GateRefusal(
                                ActionResult(ActionStatus.UNKNOWN, "commit_exception"),
                                Stage.NEEDS_RECONCILE,
                            ),
                        ),
                    )
                }
            }
            val commit = when (finalOutcome) {
                is FinalOutcome.Refuse -> return finalOutcome.outcome
                is FinalOutcome.Commit -> finalOutcome.commit
            }

            try {
                val result = commit.awaitResult()
                if (sendIsAuthorised && result.status == ActionStatus.NOT_DISPATCHED && commit.confirmedNoInput) {
                    config.sendGuard.onDispatchNotPerformed(approval)
                }
                val live = liveOwner()
                val sameOwner = capturedOwner.taskId == live.taskId && capturedOwner.epoch == live.epoch
                val sameSession = serviceSession() == (approval?.serviceSessionId ?: serviceSession())
                val decided = if (sameOwner && sameSession) {
                    result
                } else if (result.status == ActionStatus.COMPLETED || result.status == ActionStatus.DISPATCHED) {
                    ActionResult(ActionStatus.UNKNOWN, "late_result_owner_changed")
                } else {
                    result
                }
                return GateOutcome(
                    result = decided,
                    dispatched = decided.status != ActionStatus.NOT_DISPATCHED,
                    physicalEventAttempted = decided.status != ActionStatus.NOT_DISPATCHED,
                    validationObservation = validationObservation,
                )
            } finally {
                // await completion is covered by the single outer permit cleanup.
            }
            } finally {
                if (permitHeld) {
                    serviceFlight.release(permitId)
                    permitHeld = false
                }
            }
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
            expired -> GateRefusal(refuse("approval_expired"), Stage.EXPIRED)
            approval != null -> GateRefusal(refuse("owner_changed"), Stage.REJECTED)
            else -> GateRefusal(refuse("owner_changed"), Stage.REJECTED)
        }
        return GateOutcome(refusal.result, dispatched = false, refusal = refusal)
    }

    private fun stopBlocks(): Boolean = stopController.isStopped() && !mutations.skipStopCheck

    private fun refuse(reason: String): ActionResult = ActionResult(ActionStatus.NOT_DISPATCHED, reason)

    /** A SetText aimed at a password or one-time-code field: refused, never dispatched. */
    private fun credentialRefusal(request: ActionRequest, observation: Observation): GateRefusal? {
        if (request.params !is dev.pocketagent.contracts.ActionParams.SetText &&
            request.params !is dev.pocketagent.contracts.ActionParams.SetTextAt
        ) return null
        if (!SensitivityRules.isCredentialTarget(request, observation)) return null
        return GateRefusal(refuse("sensitive_field"), Stage.REJECTED)
    }
}
