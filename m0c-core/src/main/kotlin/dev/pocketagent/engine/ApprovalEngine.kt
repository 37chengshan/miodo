package dev.pocketagent.engine

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.ApprovalContract
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Authenticator
import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.EffectDigest
import dev.pocketagent.contracts.EffectDigests
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.Evidence
import dev.pocketagent.contracts.InputBackend
import dev.pocketagent.contracts.JournalEvent
import dev.pocketagent.contracts.JournalStore
import dev.pocketagent.contracts.MAIN_DISPLAY_ID
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationBackend
import dev.pocketagent.contracts.RecoveryDisposition
import dev.pocketagent.contracts.RecoveryRecord
import dev.pocketagent.contracts.Stage
import dev.pocketagent.contracts.TargetDigests
import dev.pocketagent.contracts.kind

/**
 * The M0-C approval / stop / journal engine (v2).
 *
 * Safety properties:
 * - sensitivity comes only from observed semantics (labels, descendant/overlap,
 *   element flags, editor actions), never from plan claims;
 * - the approval digest binds the observed package/window/ref/role and the
 *   observed conversation title/body;
 * - after the write-ahead `dispatched` line the gate revalidates at the actual
 *   enqueue boundary and can cancel before any physical event;
 * - a sensitive injection is never retried when its acknowledgement is
 *   uncertain; the result becomes UNKNOWN/NeedsOwner;
 * - recovery completes only on attributable new-effect evidence.
 */
class ApprovalEngine(
    private val config: EngineConfig,
    observationBackend: ObservationBackend,
    private val inputBackend: InputBackend,
    private val authenticator: Authenticator,
    private val clock: Clock,
    private val store: JournalStore,
    private val mutations: Mutations = Mutations(),
    private val hooks: EngineHooks = EngineHooks.NONE,
    private val admissionHooks: AdmissionHooks = AdmissionHooks.NONE,
    private val serviceFlight: ServiceFlight = ServiceFlight(),
) {
    private val rawObservationBackend = observationBackend
    @Volatile private var pixelObservationEnricher: ((Observation) -> Observation)? = null

    /** Host pixel evidence must reach every gate read, including the post-auth and enqueue revalidations. */
    fun installPixelObservationEnricher(enricher: ((Observation) -> Observation)?) {
        pixelObservationEnricher = enricher
    }

    private val observationBackend = object : ObservationBackend by rawObservationBackend {
        override fun observe(taskId: String, epoch: Long): Observation {
            val raw = rawObservationBackend.observe(taskId, epoch)
            if (!ObservationFacts.isWeakTreeForOcr(raw)) return raw
            val reader = pixelObservationEnricher ?: return raw
            val pixels = reader(raw)
            // An enricher supplies evidence, never a different display/lease/stamp or permission decision.
            if (pixels.channel != "ocr" || (pixels.elements + listOfNotNull(pixels.ocrInput)).any { element ->
                    element.displayId != raw.displayId || raw.windows.none {
                        it.pkg == element.pkg && it.windowId == element.windowId && !it.ownedByUs
                    }
                }) return raw
            return raw.copy(elements = pixels.elements, ocrInput = pixels.ocrInput, channel = pixels.channel,
                treeProblem = pixels.treeProblem)
        }
    }

    private val journal = JournalWriter(store, clock)
    val stopController: StopController = StopController(clock).apply {
        artificialWaitMillis = if (mutations.waitUnderCommitLock) 700L else 0L
    }
    internal val tokens = ApprovalTokenStore(skipConsume = { mutations.skipTokenConsume })
    private val gate = DispatchGate(
        config = config,
        clock = clock,
        journal = journal,
        stopController = stopController,
        tokens = tokens,
        mutations = mutations,
        hooks = hooks,
        inputBackend = inputBackend,
        admissionHooks = admissionHooks,
        latestContentVersion = { observationBackend.latestContentVersion() },
        serviceSession = { config.serviceSessionId },
        serviceFlight = serviceFlight,
    )

    private var taskId: String = config.taskId
    private var epoch: Long = config.epoch
    private var approvalCounter: Long = 0

    /**
     * Unique across every engine a task uses, not just this one (11-22, OCR).
     *
     * A staged cross-app task builds one engine per stage under one task id, and each counter starts at zero, so
     * the first card of two stages was `ap-<task>-1` twice. The authenticator's bridge routes a result by that id
     * alone: a fill stage's prompt still open after its timeout could have answered the send stage's card. The
     * action id differs between stages (each loop has its own prefix), and the counter keeps two cards for one
     * action apart.
     */
    private fun approvalIdFor(actionId: String): String = "ap-$taskId-$actionId-${++approvalCounter}"

    var state: TaskState = TaskState.IDLE
        private set

    val journalEvents: List<JournalEvent>
        get() = journal.events

    val stopMetrics: StopMetrics
        get() = stopController.metrics

    fun stop(): StopReport = stopController.stop()

    fun restartTask(newTaskId: String = taskId, newEpoch: Long) {
        require(newEpoch > epoch) { "new epoch must advance: $newEpoch <= $epoch" }
        stopController.withCommitLock {
            // Recheck inside admission: a delayed restart must not regress epoch.
            if (newEpoch > epoch) {
                taskId = newTaskId
                epoch = newEpoch
                state = TaskState.IDLE
            }
        }
    }

    /**
     * The screen this run would act on, through the same backend the gate uses.
     *
     * Exposed for the loop, which must plan against the observation the gate will verify against: a second
     * backend reading the same display separately would drift, and the drift would look like a stale plan.
     */
    fun observeForLoop(): dev.pocketagent.contracts.Observation =
        observationBackend.observe(taskId, config.epoch)

    /**
     * The backend's current stamp, without a capture.
     *
     * The loop asks this before submitting, so a screen that moved while the model was thinking is refused
     * instead of acted on. It is a peek: capturing here would make every comparison look like a change.
     */
    fun latestStampForRun(): dev.pocketagent.contracts.ObservationStamp? =
        (rawObservationBackend as? dev.pocketagent.contracts.DisplayObservationBackend)?.currentStamp()

    /** A coordinate retry of a semantic click may only hit the same ordinary control. */
    fun submit(request: ActionRequest, retryingTap: Boolean = false): FlowResult {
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
        // M11: a system intent is judged before anything is prepared, and before the owner is asked what the
        // answer would be about: what the numbers say, then which app would receive it. A refusal here costs
        // nothing — no capture, no card, no shell command — which is the point of checking this early, and it is
        // what keeps "the owner approved an alarm, then the phone turned out to have no clock app" from happening.
        (request.params as? ActionParams.System)?.let { sys ->
            when (val verdict = dev.pocketagent.sysintent.SystemIntents.check(sys.intent, config.intentHandlers.resolve(sys.intent))) {
                is dev.pocketagent.sysintent.SystemIntentResult.Refused ->
                    return reject(request.actionId, verdict.code.wire, approval = null)
                // The owner's word is required: the classification below takes the outward-intent path, which is
                // the one place that asks and that binds the ticket to the event itself.
                is dev.pocketagent.sysintent.SystemIntentResult.NeedsOwner -> Unit
                // Nothing stands in the way: the intent is this caller's to send.
                dev.pocketagent.sysintent.SystemIntentResult.Started -> Unit
            }
        }

        // Enter and search send whatever is focused. Without an element there is nothing an approval could be bound to,
        // so a bare key is refused by name; submitting a field goes through [ActionParams.EditorAction], which has one.
        (request.params as? ActionParams.Key)?.let { key ->
            if (dev.pocketagent.contracts.KeySpec.of(key.keyCode)?.submits != false) {
                return reject(request.actionId, "key_submit_needs_field", approval = null)
            }
        }

        val observation = observationBackend.observe(taskId, epoch)
        if (stopBlocks()) return stopped(request.actionId)
        observationProblem(observation, minGeneration = 0, request = request)?.let { problem ->
            return handoff(request.actionId, problem, approval = null)
        }

        val candidateTarget = ObservationFacts.observedTarget(request, observation)
        if (request.params is ActionParams.EditorAction &&
            !mutations.editorActionAnyRole &&
            candidateTarget?.role != dev.pocketagent.contracts.ElementRole.EDIT_TEXT
        ) {
            return reject(request.actionId, "editor_action_requires_editable_target", approval = null)
        }
        val reason = SensitivityRules.classify(
            request = request,
            observation = observation,
            skipObservedSemantics = mutations.skipSubtreeSensitivity,
            unknownAsSafe = mutations.unknownSemanticsAsSafe,
            anyHitLabelMakesSafe = mutations.anyHitLabelMakesSafe,
        )
        val sendBoundRequest = candidateTarget?.let { bindToObserved(request, it) }
        val guardSaysSend = sendBoundRequest != null && config.sendGuard !== SendGuard.NONE &&
            config.sendGuard.isSend(sendBoundRequest, observation)
        if (guardSaysSend && (request.params == ActionParams.DoubleTap || request.params is ActionParams.Swipe)) {
            return reject(request.actionId, "send_requires_single_action", approval = null)
        }
        if (retryingTap && (reason != SensitivityReason.NONE || guardSaysSend ||
                !matchesTapRetryTarget(request, candidateTarget))) {
            return reject(request.actionId, "target_identity_changed", approval = null)
        }
        // A credential field is refused outright, before any approval exists to be granted.
        // There is deliberately no branch here that turns this into an approval request: the
        // owner's "yes" must not be able to make the agent type their password.
        if (reason == SensitivityReason.SENSITIVE_FIELD) {
            return reject(request.actionId, "sensitive_field", approval = null)
        }
        if (reason == SensitivityReason.NONE && !guardSaysSend) {
            return dispatchWithoutApproval(request, observation, retryingTap)
        }

        // A system intent has no element: the whole reason it is sensitive is what it would do, not what is on
        // screen. It therefore cannot take the element-bound path below (that would hand off as
        // `target_unobservable`), and it needs its own: the owner confirms the event on our card, and what binds
        // the ticket is the intent itself.
        (request.params as? ActionParams.System)?.let { sys ->
            if (reason == SensitivityReason.OUTWARD_INTENT) {
                return requestIntentApproval(request, sys.intent, observation)
            }
        }

        val observedTarget = candidateTarget
            ?: return handoff(request.actionId, "target_unobservable", approval = null)
        val bound = requireNotNull(sendBoundRequest)
        val sendEffect = ObservationFacts.effectFor(bound, observation, config.recipientRef)
        if (sendEffect == null && guardSaysSend) {
            return handoff(request.actionId, "effect_unobservable", approval = null)
        }
        val (effectDigest, contract, isSend, boundRequest) = if (sendEffect != null) {
            Quad(
                sendEffect,
                ApprovalContract.Send,
                config.sendGuard === SendGuard.NONE || guardSaysSend,
                bound,
            )
        } else {
            if (ObservationFacts.isTargetWindowOccluded(
                    observation,
                    observedTarget.pkg,
                    observedTarget.windowId,
                    observedTarget.bounds,
                )
            ) {
                return handoff(request.actionId, "occluded_by_window", approval = null)
            }
            val targetDescription = genericTargetDescription(observedTarget)
            val windowHash = ObservationFacts.windowIdentityHash(observation)
            val beforeSignature = ObservationFacts.screenSignature(observation)
            val genericContract = ApprovalContract.GenericSensitiveAction(
                targetDescription = targetDescription,
                targetBounds = observedTarget.bounds,
                windowIdentityHash = windowHash,
                beforeScreenSignature = beforeSignature,
                targetHint = observedTarget.hint,
                targetStateDescription = observedTarget.stateDescription,
                targetEnabled = observedTarget.enabled,
            )
            val b = observedTarget.bounds
            val genericDigest = EffectDigests.compute(
                recipient = observedTarget.pkg,
                body = "$targetDescription@[${b.left},${b.top},${b.right},${b.bottom}]#$windowHash",
            )
            Quad(
                genericDigest,
                genericContract,
                false,
                bindToObserved(request, observedTarget, preserveLabel = targetDescription),
            )
        }
        // M08c: every send is the owner's own confirmation, whatever the approval mode would otherwise do. The
        // guard identifies the send class from the pre-card screen; the field is what the authenticator consumes.
        val requiresHuman = config.sendGuard.requiresOwner(boundRequest, observation)
        val approval = Approval(
            approvalId = approvalIdFor(request.actionId),
            taskId = taskId,
            epoch = epoch,
            serviceSessionId = config.serviceSessionId,
            ttl = clock.now() + config.approvalTtlMillis,
            action = boundRequest,
            targetDigest = TargetDigests.compute(observedTarget),
            effectDigest = effectDigest,
            observedGeneration = observation.generation,
            observedIncarnation = observation.incarnation,
            issuedElapsed = clock.elapsedRealtime(),
            ttlElapsed = clock.elapsedRealtime() + config.approvalTtlMillis,
            // Frozen now: the two later re-checks compare the live binding against this, so a screen that is
            // replaced or rebound mid-approval cannot inherit the permission.
            displayBinding = gate.bindingFor(boundRequest.target.displayId),
            requiresHumanConfirmation = requiresHuman,
            isSend = isSend,
            contract = contract,
        )
        // M08c: the conversation is bound against this exact observation, before the card exists: an approval
        // process that lands on a same-named conversation afterwards cannot rebind what the owner saw.
        config.sendGuard.onApprovalSnapshot(boundRequest, observation, approval)?.let { problem ->
            journal.record(
                taskId = taskId,
                actionId = request.actionId,
                stage = Stage.DENIED,
                mapOf("approvalId" to approval.approvalId, "reason" to problem.wire, "at" to "approval_snapshot"),
            )
            return reject(request.actionId, problem.wire, approval = null)
        }
        journal.record(
            taskId = taskId,
            actionId = request.actionId,
            stage = Stage.APPROVAL_REQUESTED,
            detail = mapOf(
                "approvalId" to approval.approvalId,
                "recipient" to effectDigest.recipient,
                "body" to effectDigest.body,
                "targetPkg" to observedTarget.pkg,
                "targetRef" to observedTarget.ref,
                "windowId" to observedTarget.windowId.toString(),
                "generation" to observation.generation.toString(),
                "reason" to reason.name.lowercase(),
                "contract" to contractTag(contract),
            ),
        )
        state = TaskState.AWAITING_APPROVAL

        val authResult = authenticator.requestAuth(approval)
        return handleAuth(approval.copy(authResult = authResult), authResult, observation)
    }

    /**
     * Asks the owner to confirm a system intent.
     *
     * Deliberately **not** the element-bound path above, because an intent names no element: there is no target to
     * bind, no digest to revalidate against a fresh observation, and no display binding to recheck — nothing on any
     * screen changes what "post this event" means.
     *
     * What the owner is confirming is the event itself, so that is what the ticket carries: the card shows the
     * title in the recipient row and the time and place in the body row, and [Approval.effectDigest] is computed
     * from those same strings. Re-reading them from the approval — rather than from the request — is what makes the
     * ticket describe what was shown even if the request is somehow reused.
     */
    private fun requestIntentApproval(
        request: ActionRequest,
        intent: dev.pocketagent.sysintent.SystemIntent,
        observation: Observation,
    ): FlowResult {
        val (what, whenWhere) = dev.pocketagent.sysintent.SystemIntents.cardFacts(intent)
            ?: return reject(request.actionId, "intent_card_facts_missing", approval = null)
        val effectDigest = EffectDigests.compute(recipient = what, body = whenWhere)
        val approval = Approval(
            approvalId = approvalIdFor(request.actionId),
            taskId = taskId,
            epoch = epoch,
            serviceSessionId = config.serviceSessionId,
            ttl = clock.now() + config.approvalTtlMillis,
            action = request,
            // No element to identify. The digests below are what the revalidation compares, and they are built from
            // the event rather than from a screen, which is the honest equivalent.
            targetDigest = dev.pocketagent.contracts.TargetDigest(
                pkg = request.target.pkg,
                windowId = request.target.windowId,
                ref = "",
                role = null,
                label = null,
                sha256 = EffectDigests.sha256("intent=${request.params::class.simpleName}"),
            ),
            effectDigest = effectDigest,
            observedGeneration = observation.generation,
            observedIncarnation = observation.incarnation,
            issuedElapsed = clock.elapsedRealtime(),
            ttlElapsed = clock.elapsedRealtime() + config.approvalTtlMillis,
            displayBinding = gate.bindingFor(request.target.displayId),
            contract = ApprovalContract.SystemIntent,
        )
        journal.record(
            taskId = taskId,
            actionId = request.actionId,
            stage = Stage.APPROVAL_REQUESTED,
            detail = mapOf(
                "approvalId" to approval.approvalId,
                // The same two facts a send carries, which is what makes the card and the journal describe the same
                // thing.
                "recipient" to effectDigest.recipient,
                "body" to effectDigest.body,
                "targetPkg" to request.target.pkg,
                "kind" to "system_intent",
                "generation" to observation.generation.toString(),
                "reason" to SensitivityReason.OUTWARD_INTENT.name.lowercase(),
            ),
        )
        state = TaskState.AWAITING_APPROVAL
        val authResult = authenticator.requestAuth(approval)
        return handleAuth(approval.copy(authResult = authResult), authResult, observation)
    }

    private fun bindToObserved(
        request: ActionRequest,
        element: Element,
        preserveLabel: String? = null,
    ): ActionRequest =
        request.copy(
            target = request.target.copy(
                ref = element.ref,
                pkg = element.pkg,
                windowId = element.windowId,
                windowType = request.target.windowType,
                role = element.role,
                label = preserveLabel,
            ),
        )

    private fun matchesTapRetryTarget(request: ActionRequest, element: Element?): Boolean =
        request.params is ActionParams.TapAt && element != null &&
            element.visible && element.enabled && element.actionable &&
            element.ref == request.target.ref && element.pkg == request.target.pkg &&
            element.windowId == request.target.windowId && element.role == request.target.role &&
            (element.label ?: element.value) == request.target.label

    private fun dispatchWithoutApproval(
        request: ActionRequest,
        observation: Observation,
        retryingTap: Boolean,
    ): FlowResult {
        val captured = TaskOwnership(taskId, epoch)
        fun verifyNonSensitive(fresh: Observation): EnqueueRevalidation {
            if (stopBlocks()) {
                return EnqueueRevalidation.Cancel(
                    ActionResult(ActionStatus.NOT_DISPATCHED, "stopped"),
                    Stage.STOPPED,
                )
            }
            val problem = observationProblem(
                fresh,
                minGeneration = observation.generation,
                request = request,
                observedIncarnation = observation.incarnation,
            )
            if (problem != null) {
                if (problem == "vd_frame_stale") {
                    return EnqueueRevalidation.Cancel(
                        ActionResult(ActionStatus.NOT_DISPATCHED, problem), Stage.REJECTED,
                    )
                }
                return EnqueueRevalidation.Cancel(
                    ActionResult(ActionStatus.UNKNOWN, problem),
                    Stage.NEEDS_RECONCILE,
                )
            }
            if (ObservationFacts.foregroundPackage(fresh) != request.target.pkg) {
                return EnqueueRevalidation.Cancel(
                    ActionResult(ActionStatus.UNKNOWN, "foreground_changed_at_commit"),
                    Stage.NEEDS_RECONCILE,
                )
            }
            // A system intent has no element to re-check, and that is not a gap: what could change under it is the
            // task's ownership of the screen, which the foreground check above already covers. The event it posts
            // is whatever the owner approved, and that was fixed when the card was shown.
            val freshTarget = ObservationFacts.observedTarget(request, fresh)
            if (retryingTap && !matchesTapRetryTarget(request, freshTarget)) {
                return EnqueueRevalidation.Cancel(
                    ActionResult(ActionStatus.NOT_DISPATCHED, "target_identity_changed"),
                    Stage.REJECTED,
                )
            }
            if (!ObservationFacts.actsOnTheWindow(request.params) && freshTarget == null) {
                return EnqueueRevalidation.Cancel(
                    ActionResult(ActionStatus.UNKNOWN, "target_unobservable_at_commit"),
                    Stage.NEEDS_RECONCILE,
                )
            }
            val reason = SensitivityRules.classify(
                request = request,
                observation = fresh,
                skipObservedSemantics = mutations.skipSubtreeSensitivity,
                unknownAsSafe = mutations.unknownSemanticsAsSafe,
                anyHitLabelMakesSafe = mutations.anyHitLabelMakesSafe,
            )
            if (reason == SensitivityReason.SENSITIVE_FIELD) {
                // The field turned into a password/OTP box while we were on the way to it.
                return EnqueueRevalidation.Cancel(
                    ActionResult(ActionStatus.NOT_DISPATCHED, "sensitive_field"),
                    Stage.REJECTED,
                )
            }
            if (reason != SensitivityReason.NONE) {
                return EnqueueRevalidation.Cancel(
                    ActionResult(ActionStatus.UNKNOWN, "became_sensitive_at_commit"),
                    Stage.NEEDS_RECONCILE,
                )
            }
            return EnqueueRevalidation.Ok(fresh)
        }

        val revalidate: (() -> EnqueueRevalidation)? = if (mutations.nullRevalidateForSafe) {
            null
        } else {
            { if (stopBlocks()) verifyNonSensitive(observation) else verifyNonSensitive(observationBackend.observe(taskId, epoch)) }
        }
        val finalCheck: ((Observation) -> EnqueueRevalidation)? =
            if (mutations.nullRevalidateForSafe) null else ::verifyNonSensitive

        val outcome = gate.dispatch(
            request = request,
            approval = null,
            capturedOwner = captured,
            liveOwner = { TaskOwnership(taskId, epoch) },
            sensitive = false,
            expectedTargetDigest = null,
            expectedEffectDigest = null,
            preBubbleCount = 0,
            observedGeneration = observation.generation,
            observedIncarnation = observation.incarnation,
            fallbackObservation = observation,
            latestGeneration = { observationBackend.latestGeneration() },
            revalidate = revalidate,
            finalCheck = finalCheck,
        )
        if (!outcome.dispatched) {
            val refusal = outcome.refusal
            if (refusal != null) return refuse(refusal, request.actionId, approval = null)
            journal.record(
                taskId,
                request.actionId,
                Stage.HANDOFF,
                buildMap {
                    put("reason", outcome.result.reason ?: "input_not_dispatched")
                    // CAP-2: a commit that refused on its own (an occluder, a vanished node) carries the device's
                    // note; the sensitive path records it, and a non-sensitive tap must name it too.
                    outcome.result.evidence?.note?.let { put("occluder", it) }
                },
            )
            state = TaskState.NEEDS_OWNER
            return FlowResult(TaskState.NEEDS_OWNER, outcome.result)
        }
        return when (outcome.result.status) {
            ActionStatus.COMPLETED -> {
                journal.record(taskId, request.actionId, Stage.COMPLETED, mapOf("reason" to "non_sensitive"))
                journal.record(taskId, request.actionId, Stage.REPORTED)
                state = TaskState.COMPLETED
                FlowResult(TaskState.COMPLETED, outcome.result)
            }

            ActionStatus.DISPATCHED, ActionStatus.UNKNOWN -> {
                journal.record(taskId, request.actionId, Stage.UNKNOWN, mapOf("reason" to "non_sensitive_uncertain"))
                journal.record(taskId, request.actionId, Stage.REPORTED)
                state = TaskState.NEEDS_OWNER
                FlowResult(TaskState.NEEDS_OWNER, outcome.result)
            }

            ActionStatus.NOT_DISPATCHED -> {
                journal.record(
                    taskId,
                    request.actionId,
                    Stage.HANDOFF,
                    buildMap {
                        put("reason", outcome.result.reason ?: "not_dispatched")
                        // A refused tap names what covered it: kind and package, never its text.
                        outcome.result.evidence?.note?.let { put("occluder", it) }
                    },
                )
                state = TaskState.NEEDS_OWNER
                FlowResult(TaskState.NEEDS_OWNER, outcome.result)
            }
        }
    }

    private fun handleAuth(approval: Approval, authResult: AuthResult, approvedObservation: Observation): FlowResult {
        if (stopBlocks()) return stopped(approval.action.actionId, approval)
        return when (authResult) {
            AuthResult.NO_SECURE_LOCK -> handoff(approval.action.actionId, "no_secure_lock", approval)

            // B3 (11-29 walk, ~95 s): the card ran out unanswered. This is not the owner's "no": it gets its own
            // code and stage so the model may ask again and neither the card nor the chat says they cancelled.
            AuthResult.EXPIRED -> {
                journal.record(
                    taskId,
                    approval.action.actionId,
                    Stage.EXPIRED,
                    mapOf("approvalId" to approval.approvalId, "reason" to "approval_expired"),
                )
                state = TaskState.EXPIRED
                FlowResult(TaskState.EXPIRED, ActionResult(ActionStatus.NOT_DISPATCHED, "approval_expired"), approval)
            }

            AuthResult.CANCEL, AuthResult.FAIL -> {
                val reason = if (authResult == AuthResult.CANCEL) "auth_cancel" else "auth_fail"
                journal.record(
                    taskId,
                    approval.action.actionId,
                    Stage.DENIED,
                    mapOf("approvalId" to approval.approvalId, "reason" to reason),
                )
                state = TaskState.IDLE
                FlowResult(TaskState.IDLE, ActionResult(ActionStatus.NOT_DISPATCHED, reason), approval)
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
                        "targetRef" to approval.action.target.ref,
                        "windowId" to approval.action.target.windowId.toString(),
                    ),
                )
                state = TaskState.AUTHORIZED
                dispatchApproved(approval, approvedObservation)
            }
        }
    }

    private fun dispatchApproved(approval: Approval, approvedObservation: Observation): FlowResult {
        val actionId = approval.action.actionId
        if (stopBlocks()) return stopped(actionId, approval)

        // Round 2: the display binding is re-read here — this runs both when authentication returns and again
        // immediately before the commit, and `mutations.skipRecheck` must not skip it: a lease that expired, a
        // helper that exited, a link that dropped or a display id reused for a new screen all revoke the approval
        // before any physical input.
        val liveBinding = gate.bindingFor(approval.action.target.displayId)
        if (liveBinding != approval.displayBinding) {
            return handoff(actionId, "display_binding_changed", approval)
        }

        val observation = observationBackend.observe(taskId, epoch)
        if (stopBlocks()) return stopped(actionId, approval)

        val target = if (!mutations.skipRecheck) {
            observationProblem(
                observation,
                approval.observedGeneration,
                approval.action,
                observedIncarnation = approval.observedIncarnation,
            )?.let { problem ->
                return handoff(actionId, problem, approval)
            }
            if (ObservationFacts.foregroundPackage(observation) != approval.action.target.pkg) {
                return handoff(actionId, "foreground_mismatch", approval)
            }
            // An intent is not bound to an element, so there is nothing to re-read and no effect digest to
            // recompute: the owner approved a specific event and that is fixed in the ticket. What this pass still
            // proves for it is what is above — the display binding, the epoch and the task's ownership of the
            // foreground — which is everything an intent can change under.
            val isIntent = approval.action.params is ActionParams.System
            val observedTarget = if (isIntent) {
                null
            } else {
                ObservationFacts.observedTarget(approval.action, observation)
                    ?: return handoff(actionId, "target_unobservable", approval)
            }
            if (!isIntent) {
                if (TargetDigests.compute(observedTarget!!) != approval.targetDigest) {
                    return handoff(actionId, "target_identity_changed", approval)
                }
                when (val contract = approval.contract) {
                    is ApprovalContract.GenericSensitiveAction -> {
                        if (ObservationFacts.isTargetWindowOccluded(
                                observation,
                                approval.action.target.pkg,
                                approval.action.target.windowId,
                                contract.targetBounds,
                            )
                        ) {
                            return handoff(actionId, "occluded_by_window", approval)
                        }
                        if (!matchesGenericContract(observedTarget, observation, contract)) {
                            return handoff(actionId, "target_identity_changed", approval)
                        }
                    }
                    ApprovalContract.Send, ApprovalContract.SystemIntent -> {
                        val effect = ObservationFacts.effectFor(approval.action, observation, config.recipientRef)
                            ?: return handoff(actionId, "effect_unobservable", approval)
                        if (effect != approval.effectDigest) {
                            return handoff(actionId, "effect_digest_mismatch", approval)
                        }
                    }
                }
            }
            observedTarget
        } else {
            null
        }
        // M08c: the snapshot the guard bound the conversation from must be the one the approval was issued
        // against — its generation and incarnation, not the fresh capture's. A new capture advances the
        // generation on every real backend, so requiring the fresh observation to equal the old one would refuse
        // every send on a device. What the fresh screen still has to satisfy is everything below (target, effect,
        // lease/display binding) plus the guard's stable route.
        if (config.sendGuard.isSend(approval.action, approvedObservation) &&
            !mutations.skipRecheck &&
            (approvedObservation.generation != approval.observedGeneration ||
                approvedObservation.incarnation != approval.observedIncarnation)
        ) {
            return handoff(actionId, "approval_snapshot_stamp_mismatch", approval)
        }

        val isIntentAction = approval.action.params is ActionParams.System
        val isGenericSensitive = approval.contract is ApprovalContract.GenericSensitiveAction
        val observedEffect = if (!mutations.skipRecheck && !isIntentAction && !isGenericSensitive) {
            ObservationFacts.effectFor(approval.action, observation, config.recipientRef)!!
        } else {
            // For an intent or generic sensitive action there is no chat-bubble effect to read;
            // the ticket's own digest is what was approved and bound.
            approval.effectDigest
        }
        val baselineBubbles = if (!mutations.skipRecheck && !isIntentAction && !isGenericSensitive) {
            ObservationFacts.bubbleCount(observation, approval.action.target.pkg, observedEffect.body)
        } else {
            0
        }

        fun verifySensitive(fresh: Observation): EnqueueRevalidation {
            if (stopBlocks()) {
                return EnqueueRevalidation.Cancel(
                    ActionResult(ActionStatus.NOT_DISPATCHED, "stopped"),
                    Stage.STOPPED,
                )
            }
            val problem = observationProblem(
                fresh,
                approval.observedGeneration,
                approval.action,
                observedIncarnation = approval.observedIncarnation,
            )
            if (problem != null) {
                if (problem == "vd_frame_stale") {
                    return EnqueueRevalidation.Cancel(
                        ActionResult(ActionStatus.NOT_DISPATCHED, problem), Stage.REJECTED,
                    )
                }
                return EnqueueRevalidation.Cancel(
                    ActionResult(ActionStatus.UNKNOWN, problem),
                    Stage.NEEDS_RECONCILE,
                )
            }
            if (ObservationFacts.foregroundPackage(fresh) != approval.action.target.pkg) {
                return EnqueueRevalidation.Cancel(
                    ActionResult(ActionStatus.UNKNOWN, "foreground_changed_at_commit"),
                    Stage.NEEDS_RECONCILE,
                )
            }
            // An intent has no element and no screen effect: the checks above (stop, observation problem, foreground)
            // are the whole set of things that can change under it.
            if (approval.action.params is ActionParams.System) return EnqueueRevalidation.Ok(fresh)
            val genericContract = approval.contract as? ApprovalContract.GenericSensitiveAction
            if (genericContract != null &&
                ObservationFacts.isTargetWindowOccluded(
                    fresh,
                    approval.action.target.pkg,
                    approval.action.target.windowId,
                    genericContract.targetBounds,
                )
            ) {
                return EnqueueRevalidation.Cancel(
                    ActionResult(ActionStatus.NOT_DISPATCHED, "occluded_by_window"),
                    Stage.HANDOFF,
                )
            }
            val freshTarget = ObservationFacts.observedTarget(approval.action, fresh)
            val validAtCommit = when (val contract = approval.contract) {
                is ApprovalContract.GenericSensitiveAction ->
                    freshTarget != null &&
                        TargetDigests.compute(freshTarget) == approval.targetDigest &&
                        matchesGenericContract(freshTarget, fresh, contract)
                ApprovalContract.Send, ApprovalContract.SystemIntent -> {
                    val freshEffect = ObservationFacts.effectFor(approval.action, fresh, config.recipientRef)
                    freshTarget != null &&
                        TargetDigests.compute(freshTarget) == approval.targetDigest &&
                        freshEffect == approval.effectDigest
                }
            }
            if (!validAtCommit) {
                return EnqueueRevalidation.Cancel(
                    ActionResult(ActionStatus.UNKNOWN, "effect_changed_at_commit"),
                    Stage.NEEDS_RECONCILE,
                )
            }
            return EnqueueRevalidation.Ok(fresh)
        }

        val finalCheck: ((Observation) -> EnqueueRevalidation)? =
            if (mutations.skipRecheck) null else ::verifySensitive
        val revalidate: (() -> EnqueueRevalidation)? = if (mutations.skipRecheck) {
            null
        } else {
            { if (stopBlocks()) verifySensitive(observation) else verifySensitive(observationBackend.observe(taskId, epoch)) }
        }

        val capturedOwner = TaskOwnership(taskId, epoch)
        val outcome = gate.dispatch(
            request = approval.action,
            approval = approval,
            capturedOwner = capturedOwner,
            liveOwner = { TaskOwnership(taskId, epoch) },
            sensitive = true,
            expectedTargetDigest = target?.let { TargetDigests.compute(it) } ?: approval.targetDigest,
            expectedEffectDigest = observedEffect,
            preBubbleCount = baselineBubbles,
            observedGeneration = observation.generation,
            observedIncarnation = observation.incarnation,
            fallbackObservation = observation,
            latestGeneration = { observationBackend.latestGeneration() },
            revalidate = revalidate,
            finalCheck = finalCheck,
        )
        if (!outcome.dispatched) {
            // A commit that refused on its own (the hit test found an occluder, the node vanished)
            // has no gate refusal but does have a reason worth keeping: without this the owner
            // would be told "enqueue_rejected" and never learn what covered the point.
            val refusal = outcome.refusal ?: run {
                journal.record(
                    taskId,
                    actionId,
                    Stage.HANDOFF,
                    buildMap {
                        put("reason", outcome.result.reason ?: "enqueue_rejected")
                        outcome.result.evidence?.note?.let { put("occluder", it) }
                    },
                )
                state = TaskState.NEEDS_OWNER
                return FlowResult(TaskState.NEEDS_OWNER, outcome.result, approval)
            }
            return when (refusal.stage) {
                Stage.STOPPED -> stopped(actionId, approval)
                Stage.NEEDS_RECONCILE -> {
                    journal.record(
                        taskId,
                        actionId,
                        Stage.NEEDS_RECONCILE,
                        mapOf("reason" to (refusal.result.reason ?: "enqueue_rejected")),
                    )
                    state = TaskState.NEEDS_OWNER
                    FlowResult(TaskState.NEEDS_OWNER, refusal.result, approval)
                }

                else -> refuse(refusal, actionId, approval)
            }
        }

        return when (outcome.result.status) {
            ActionStatus.COMPLETED, ActionStatus.DISPATCHED -> verifyAfterDispatch(
                approval = approval,
                before = outcome.validationObservation ?: observation,
                baselineBubbles = baselineBubbles,
                inputResult = outcome.result,
            ).copy(sendBaseline = outcome.validationObservation?.takeIf { approval.isSend }?.let(::SendDispatchBaseline))

            ActionStatus.UNKNOWN -> {
                journal.record(taskId, actionId, Stage.UNKNOWN, mapOf("reason" to "input_uncertain"))
                journal.record(taskId, actionId, Stage.REPORTED)
                state = if (stopController.isStopped()) TaskState.UNKNOWN else TaskState.NEEDS_OWNER
                FlowResult(state, outcome.result, approval,
                    outcome.validationObservation?.takeIf { approval.isSend }?.let(::SendDispatchBaseline))
            }

            // Unreachable by construction: `dispatch` reports `dispatched = false` exactly when the
            // status is NOT_DISPATCHED, and that case returned above. Kept for exhaustiveness.
            ActionStatus.NOT_DISPATCHED -> FlowResult(TaskState.NEEDS_OWNER, outcome.result, approval)
        }
    }

    /**
     * @param before the observation the action was admitted against; the non-send IME submit's proof is a diff
     *   against it (CAP-2, [SubmitEffect]), while a send keeps the bubble rule.
     */
    private fun verifyAfterDispatch(
        approval: Approval,
        before: Observation,
        baselineBubbles: Int,
        inputResult: ActionResult,
    ): FlowResult {
        val actionId = approval.action.actionId
        // An intent does not change the screen: its proof is that the platform accepted it (and, for an alarm, that
        // the phone's own next-alarm report moved — see SystemIntents.alarmLanded). Looking for a chat bubble here
        // would always fail, and reporting "could not confirm" for an alarm that was set is worse than useless.
        (approval.action.params as? ActionParams.System)?.let { sys ->
            return finishIntent(approval, sys.intent, inputResult)
        }
        val after = observationBackend.observe(taskId, epoch)
        val genericContract = approval.contract as? ApprovalContract.GenericSensitiveAction
        // A non-send IME submit (empty body, editor action, not a send) is judged by [SubmitEffect], which needs
        // the field to be *gone* in one of its positive cases — so the generic "the target must still be there"
        // check is switched off for exactly that class, as well as for GenericSensitiveAction whose click may
        // navigate to a new page or dismiss the dialog.
        val nonSendSubmit = genericContract == null &&
            approval.effectDigest.body.isEmpty() &&
            approval.action.params is ActionParams.EditorAction &&
            !config.sendGuard.isSend(approval.action, after)
        val windowProblem = observationProblem(
            after,
            approval.observedGeneration,
            approval.action,
            observedIncarnation = approval.observedIncarnation,
            requireTarget = false,
        )
        // CAP-2: a non-send IME submit (effect body empty) is proved by the screen it changed — a new chip, a
        // consumed/cleared field, or focus moving to the body. GenericSensitiveAction is proved by foreground
        // migration, screen signature change, or target state/presence change. A send-shaped effect keeps the
        // bubble rule (same pkg + same recipient + cleared input + new bubble), even when apps like WeChat hide
        // the Send button as soon as the composer becomes empty.
        val verified = windowProblem == null && when {
            genericContract != null -> GenericActionEffect.verified(
                before = before,
                after = after,
                request = approval.action,
                contract = genericContract,
            )
            nonSendSubmit -> SubmitEffect.proved(before, after, approval.action, approval.effectDigest)
            else -> EffectVerifier.hasAttributableEffect(
                observation = after,
                pkg = approval.action.target.pkg,
                recipientRef = config.recipientRef,
                effect = approval.effectDigest,
                preBubbleCount = baselineBubbles,
            )
        }
        val problem = if (verified) {
            null
        } else {
            windowProblem ?: observationProblem(
                after,
                approval.observedGeneration,
                approval.action,
                observedIncarnation = approval.observedIncarnation,
                requireTarget = !nonSendSubmit && genericContract == null,
            )
        }
        val evidence = Evidence(
            observedAt = after.capturedAt,
            generation = after.generation,
            digest = approval.effectDigest.sha256,
            note = if (verified) "attributable_effect" else "effect_unverified:$problem",
        )
        return if (verified) {
            journal.record(taskId, actionId, Stage.COMPLETED, mapOf("digest" to approval.effectDigest.sha256))
            journal.record(taskId, actionId, Stage.REPORTED)
            state = TaskState.COMPLETED
            FlowResult(TaskState.COMPLETED, ActionResult(ActionStatus.COMPLETED, "effect_verified", evidence), approval)
        } else {
            journal.record(
                taskId,
                actionId,
                Stage.UNKNOWN,
                mapOf("reason" to (problem ?: "effect_unverified")),
            )
            journal.record(taskId, actionId, Stage.REPORTED)
            state = TaskState.NEEDS_OWNER
            FlowResult(
                TaskState.NEEDS_OWNER,
                ActionResult(ActionStatus.UNKNOWN, problem ?: "effect_unverified", evidence),
                approval,
            )
        }
    }

    /**
     * Ends an intent action.
     *
     * The input backend already said what happened, and that is the strongest evidence an intent has: it is the
     * platform's answer to the intent, not a claim by this app. A silent alarm's stronger proof (the next-alarm
     * report moving) is not available from here — that is a read of the clock app's own state, which the loop can do
     * afterwards if it wants — so this reports what was actually sent rather than inventing a verification.
     */
    private fun finishIntent(
        approval: Approval,
        intent: dev.pocketagent.sysintent.SystemIntent,
        inputResult: ActionResult,
    ): FlowResult {
        val actionId = approval.action.actionId
        val evidence = Evidence(
            observedAt = clock.now(),
            generation = approval.observedGeneration,
            digest = approval.effectDigest.sha256,
            note = "intent:${inputResult.reason}",
        )
        return if (inputResult.status == ActionStatus.COMPLETED) {
            journal.record(
                taskId,
                actionId,
                Stage.COMPLETED,
                mapOf(
                    "digest" to approval.effectDigest.sha256,
                    "kind" to intent.javaClass.simpleName,
                    "recipient" to approval.effectDigest.recipient,
                ),
            )
            journal.record(taskId, actionId, Stage.REPORTED)
            state = TaskState.COMPLETED
            FlowResult(TaskState.COMPLETED, ActionResult(ActionStatus.COMPLETED, "intent_sent", evidence), approval)
        } else {
            // `not_supported` and `launch_failed` are the backend's own words and are what the loop needs to decide
            // between "do it on the screen" and "this phone cannot".
            journal.record(
                taskId,
                actionId,
                Stage.HANDOFF,
                mapOf("reason" to (inputResult.reason ?: "intent_failed"), "kind" to intent.javaClass.simpleName),
            )
            journal.record(taskId, actionId, Stage.REPORTED)
            state = TaskState.HANDOFF
            FlowResult(TaskState.HANDOFF, inputResult, approval)
        }
    }

    /** Rebuilds state; never dispatches. Completion requires attributable new evidence. */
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
        val actionId = actionable.lastOrNull() ?: return recoverTaskLevel(events)

        val actionEvents = events.filter { it.actionId == actionId }
        fun has(stage: Stage): Boolean = actionEvents.any { it.stage == stage }
        val endedWithoutDispatch = actionEvents.any {
            it.stage == Stage.STOPPED ||
                it.stage == Stage.DENIED ||
                it.stage == Stage.HANDOFF ||
                it.stage == Stage.REJECTED ||
                it.stage == Stage.EXPIRED
        }
        val detail = actionEvents.lastOrNull { it.stage == Stage.DISPATCHED }?.detail
            ?: actionEvents.lastOrNull { it.stage == Stage.AUTHORIZED }?.detail
            ?: emptyMap()

        if (has(Stage.DISPATCHED) && !has(Stage.COMPLETED)) {
            journal.record(
                taskId,
                actionId,
                Stage.NEEDS_RECONCILE,
                mapOf("reason" to "dispatched_without_completion"),
            )
            val body = detail["body"]
            val recipient = detail["recipient"]
            val pkg = detail["targetPkg"] ?: config.targetPackage
            val preBubbleCount = detail["preBubbleCount"]?.toIntOrNull() ?: 0
            val isGenericSensitive = detail["contract"] == "generic_sensitive"
            val observation = runCatching { observationBackend.observe(taskId, epoch) }.getOrNull()
            val effect = if (body != null && recipient != null) EffectDigests.compute(recipient, body) else null
            // Generic sensitive actions lack a pre-crash baseline screen during recovery, so stay fail-closed.
            val verified = !isGenericSensitive && observation != null && effect != null && observationProblem(
                observation,
                minGeneration = detail["observedGeneration"]?.toLongOrNull() ?: 0,
                request = null,
                observedIncarnation = detail["incarnation"],
                allowIncarnationChange = true,
            ) == null && if (mutations.lenientReconcile) {
                EffectVerifier.hasAnyMatchingBubble(observation, pkg, effect)
            } else {
                EffectVerifier.hasAttributableEffect(
                    observation = observation,
                    pkg = pkg,
                    recipientRef = config.recipientRef,
                    effect = effect,
                    preBubbleCount = preBubbleCount,
                )
            }
            return if (verified) {
                journal.record(taskId, actionId, Stage.COMPLETED, mapOf("reason" to "reconciled"))
                state = TaskState.COMPLETED
                RecoveryOutcome(
                    TaskState.COMPLETED,
                    RecoveryRecord(
                        Stage.COMPLETED,
                        listOf(ActionResult(ActionStatus.COMPLETED, "reconciled")),
                        emptyList(),
                        RecoveryDisposition.RESUMABLE,
                    ),
                )
            } else {
                journal.record(taskId, actionId, Stage.HANDOFF, mapOf("reason" to "reconcile_unverified"))
                state = TaskState.NEEDS_OWNER
                val unknown = ActionResult(ActionStatus.UNKNOWN, "reconcile_unverified")
                RecoveryOutcome(
                    TaskState.NEEDS_OWNER,
                    RecoveryRecord(
                        Stage.HANDOFF,
                        listOf(unknown),
                        listOf(unknown),
                        RecoveryDisposition.NEEDS_OWNER,
                    ),
                )
            }
        }

        if (has(Stage.AUTHORIZED) && !has(Stage.DISPATCHED) && !endedWithoutDispatch) {
            journal.record(taskId, actionId, Stage.NEEDS_RECONCILE, mapOf("reason" to "authorized_without_dispatch"))
            state = TaskState.NEEDS_OWNER
            return RecoveryOutcome(
                TaskState.NEEDS_OWNER,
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
                disposition = if (last.stage == Stage.HANDOFF) RecoveryDisposition.NEEDS_OWNER else RecoveryDisposition.RESUMABLE,
            ),
        )
    }

    private fun observationProblem(
        observation: Observation,
        minGeneration: Long,
        request: ActionRequest?,
        observedIncarnation: String? = null,
        allowIncarnationChange: Boolean = false,
        /**
         * CAP-2: whether the action's element must still be in [observation]. A non-send IME submit *consumes* its
         * field (the recipient becomes a chip, the screen becomes the conversation), so requiring it after the press
         * would call every successful confirmation `target_unobservable`. The caller passes false only for that
         * class and lets [SubmitEffect] decide from the before/after pair.
         */
        requireTarget: Boolean = true,
    ): String? {
        // S3: the observation must be wholly on the display the request names — the main display for the hands-off
        // path, or a virtual one while a backend is bound to it. It used to demand MAIN_DISPLAY_ID outright, which
        // refused every virtual-display approval; the binding itself is checked earlier, in the gate's precheck.
        val expectedDisplay = request?.target?.displayId ?: MAIN_DISPLAY_ID
        if (!observation.isOnDisplay(expectedDisplay)) return "observation_wrong_display"
        if (observation.taskId != taskId) return "observation_wrong_task"
        if (observation.epoch != epoch) return "observation_wrong_epoch"
        if (observedIncarnation != null) {
            if (observation.incarnation != observedIncarnation) {
                if (!allowIncarnationChange) return "observation_incarnation_changed"
            } else if (observation.generation < minGeneration) {
                return "observation_stale_generation"
            }
        } else if (observation.generation < minGeneration) {
            return "observation_stale_generation"
        }
        val now = clock.now()
        if (observation.capturedAt > now + 2_000L) return "observation_from_future"
        if (now - observation.capturedAt > config.observationMaxAgeMillis) return "observation_stale"
        // Whitelist, not a blacklist: every window of our package is own UI except the
        // one whitelisted co-hosted target activity. Unknown activity => own UI.
        val whitelistedWindows = observation.windows.filter {
            it.pkg == config.ownPackage &&
                config.targetActivity != null &&
                it.activity == config.targetActivity
        }
        val whitelistedIds = whitelistedWindows.map { it.windowId }.filter { it != 0 }.toSet()
        if (observation.windows.any {
                it.pkg == config.ownPackage &&
                    (config.targetActivity == null || it.activity != config.targetActivity)
            }
        ) {
            return "observation_contains_own_ui"
        }
        if (observation.elements.any {
                it.pkg == config.ownPackage &&
                    (config.targetActivity == null || it.windowId !in whitelistedIds)
            }
        ) {
            return "observation_contains_own_ui"
        }
        // A tap needs an element to land on. A system intent does not: it names an alarm, an event or a page, and
        // requiring a target here refused every intent before the code that knows what to do with them could run.
        if (observation.channel == "ocr" && observation.treeProblem == "vd_frame_stale" &&
            request?.params !is ActionParams.System && request?.params !is ActionParams.Back
        ) return "vd_frame_stale"
        if (requireTarget && request != null && request.params !is ActionParams.TapAt &&
            !ObservationFacts.actsOnTheWindow(request.params) &&
            ObservationFacts.observedTarget(request, observation) == null
        ) {
            return "target_unobservable"
        }
        return null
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
        return FlowResult(TaskState.STOPPED, ActionResult(ActionStatus.NOT_DISPATCHED, "stopped"), approval)
    }

    private fun handoff(actionId: String, reason: String, approval: Approval?): FlowResult {
        journal.record(taskId, actionId, Stage.HANDOFF, mapOf("reason" to reason))
        state = TaskState.HANDOFF
        return FlowResult(TaskState.HANDOFF, ActionResult(ActionStatus.NOT_DISPATCHED, reason), approval)
    }

    private fun reject(actionId: String, reason: String, approval: Approval?): FlowResult {
        journal.record(taskId, actionId, Stage.REJECTED, mapOf("reason" to reason))
        state = TaskState.REJECTED
        return FlowResult(TaskState.REJECTED, ActionResult(ActionStatus.NOT_DISPATCHED, reason), approval)
    }

    private fun refuse(refusal: GateRefusal, actionId: String, approval: Approval?): FlowResult {
        journal.record(
            taskId,
            actionId,
            refusal.stage,
            buildMap {
                put("reason", refusal.result.reason ?: "refused")
                // CAP-2: a non-sensitive refusal can still carry the device's own explanation (what covered the
                // tap). The sensitive path records it too; one place is enough and it cannot drift.
                refusal.result.evidence?.note?.let { put("occluder", it) }
            },
        )
        state = stateForStage(refusal.stage)
        return FlowResult(state, refusal.result, approval)
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    private fun contractTag(contract: ApprovalContract): String = when (contract) {
        ApprovalContract.Send -> "send"
        is ApprovalContract.GenericSensitiveAction -> "generic_sensitive"
        ApprovalContract.SystemIntent -> "system_intent"
    }

    private fun genericTargetDescription(element: Element): String =
        element.label?.takeIf { it.isNotBlank() }
            ?: element.hint?.takeIf { it.isNotBlank() }
            ?: element.stateDescription?.takeIf { it.isNotBlank() }
            ?: element.ref

    private fun matchesGenericContract(
        element: Element,
        observation: Observation,
        contract: ApprovalContract.GenericSensitiveAction,
    ): Boolean =
        element.bounds == contract.targetBounds &&
            ObservationFacts.windowIdentityHash(observation) == contract.windowIdentityHash &&
            genericTargetDescription(element) == contract.targetDescription &&
            element.hint == contract.targetHint &&
            element.stateDescription == contract.targetStateDescription &&
            element.enabled == contract.targetEnabled

    private fun stateForStage(stage: Stage): TaskState =
        when (stage) {
            Stage.INTENT -> TaskState.IDLE
            Stage.APPROVAL_REQUESTED, Stage.APPROVAL_AUTO -> TaskState.AWAITING_APPROVAL
            Stage.AUTHORIZED -> TaskState.AUTHORIZED
            Stage.DISPATCHED -> TaskState.UNKNOWN
            Stage.COMPLETED, Stage.REPORTED -> TaskState.COMPLETED
            Stage.UNKNOWN -> TaskState.NEEDS_OWNER
            Stage.DENIED -> TaskState.IDLE
            Stage.EXPIRED -> TaskState.EXPIRED
            Stage.STOPPED -> TaskState.STOPPED
            Stage.HANDOFF -> TaskState.HANDOFF
            Stage.REJECTED -> TaskState.REJECTED
            Stage.NEEDS_RECONCILE -> TaskState.NEEDS_OWNER
        }
}

/**
 * Post-dispatch transition verifier for [ApprovalContract.GenericSensitiveAction].
 *
 * Fail-closed: an unchanged screen returns `false` (`effect_unverified`), preventing silent duplicate taps.
 * Transition holds when any attributable change occurred: foreground window migrated (including to a blocked
 * payment/bank app), screen signature changed, or the target control was consumed or changed state.
 */
object GenericActionEffect {
    fun verified(
        before: Observation,
        after: Observation,
        request: ActionRequest,
        contract: ApprovalContract.GenericSensitiveAction,
    ): Boolean {
        if (after.blockedApp && !before.blockedApp) return true
        val beforeWindow = ObservationFacts.foregroundWindow(before)
        val afterWindow = ObservationFacts.foregroundWindow(after)
        if (afterWindow != null && (
                afterWindow.pkg != beforeWindow?.pkg ||
                    afterWindow.windowId != beforeWindow.windowId ||
                    afterWindow.activity != beforeWindow.activity
                )
        ) {
            return true
        }
        val beforeSignature = ObservationFacts.screenSignature(before).ifBlank { contract.beforeScreenSignature }
        if (ObservationFacts.screenSignature(after) != beforeSignature) {
            return true
        }
        val beforeTarget = ObservationFacts.observedTarget(request, before)
        val afterTarget = ObservationFacts.observedTarget(request, after)
        if (beforeTarget != null && afterTarget == null) return true
        if (beforeTarget != null && afterTarget != null && (
                afterTarget.enabled != beforeTarget.enabled ||
                    afterTarget.checked != beforeTarget.checked ||
                    afterTarget.selected != beforeTarget.selected ||
                    afterTarget.label != beforeTarget.label ||
                    afterTarget.hint != beforeTarget.hint ||
                    afterTarget.stateDescription != beforeTarget.stateDescription ||
                    afterTarget.value != beforeTarget.value
                )
        ) {
            return true
        }
        return false
    }
}
