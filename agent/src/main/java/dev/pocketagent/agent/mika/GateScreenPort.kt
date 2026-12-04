package dev.pocketagent.agent.mika

import com.wangzan101.mika.core.uistate.ActionResult
import com.wangzan101.mika.core.uistate.BackAffordance
import com.wangzan101.mika.core.uistate.ElementLocator
import com.wangzan101.mika.core.uistate.Relocation
import com.wangzan101.mika.core.uistate.ScreenPort
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import com.wangzan101.mika.core.uistate.UiElement
import com.wangzan101.mika.core.uistate.UiStates
import com.wangzan101.mika.core.uistate.normalize
import com.wangzan101.mika.core.uistate.relocate
import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.KeySpec
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationStamp
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.agent.crossapp.SmsEvidence
import dev.pocketagent.agent.crossapp.WeChatConversation
import dev.pocketagent.agent.display.DisplayPlanningView
import dev.pocketagent.agent.display.LoopResult
import dev.pocketagent.engine.ApprovalEngine
import dev.pocketagent.engine.FlowResult
import dev.pocketagent.engine.ObservationFacts
import dev.pocketagent.sysintent.SystemIntent
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalDate
import java.time.ZoneId

/**
 * F5: the one action path between Mika's loop and this app's gate.
 *
 * Mika's loop decides *what* to do; this class decides whether it may, and is the only place a device input is
 * asked for. Everything it protects is the host's own contract, not Mika's:
 *
 *  - **The gate decides, not the loop.** Every action becomes an [ActionRequest] submitted through
 *    [ApprovalEngine], which owns `DispatchGate`, the stop latch and the send ledger. The loop never reaches an
 *    input backend, so there is no second path to bypass.
 *  - **A stale observation commits zero times.** [ActionRequest.observationGeneration] is the generation of the
 *    observation the model was looking at; a frame captured after that is refused by the engine before any input.
 *    [BoundObservation] carries the same facts the loop's own stamp does, so the two cannot disagree.
 *  - **Unknown is not success.** [ActionStatus.UNKNOWN] maps to `ToolOutcome.Uncertain` and reaches the model as an
 *    error it must reconcile, never as something that happened.
 *  - **A refusal is typed and costs nothing.** A refused action returns [ActionResult.Failed] with the gate's own
 *    code, which the loop puts on the call's `callId` as an error result.
 *
 * The port is a [ScreenPort] because that is Mika's seam, but every method that could touch the phone funnels
 * through [submit]; [ScreenPort.snapshot] is the only read, and it comes from the host's own observation backend
 * (F2's ElementCollect path) rather than a second traversal.
 *
 * ## The alias layer (F5C item 1)
 *
 * The host's refs are not unique — every Settings row carries `android:id/title` — so resolving a model's ref with
 * `firstOrNull { it.ref == ref }` is a coin toss between rows, and Mika's `@eN` argument check
 * (`mika-loop-core/.../tool/Args.kt`) is right to demand one. This port therefore mints `@e1..@eN` per read and keeps
 * a table **keyed by `snapshotId`**: alias → the exact host element. The model only ever sees those aliases, and an
 * alias read against any other snapshot — older, newer, or never issued — is refused here, before a request exists,
 * so a stale or invented ref costs zero submits.
 *
 * Why not `RefStabilizer` (`mika-loop-core/.../uistate/RefStabilizer.kt`)? Its numbering and its stale rules are the
 * ones this layer wants, but its table is `@eN → port ref **string**`, and the port would then resolve that string
 * back to an element with `firstOrNull` — the duplicate-ref coin toss again, with the ambiguity merely moved. The
 * table here holds the element itself, keyed by snapshot, so the numbering and the identity travel together.
 * (`stableRefs` stays off on this path: a second numbering layer over the same duplicate refs could only disagree.)
 */
internal class GateScreenPort(
    @Volatile private var engine: ApprovalEngine,
    /** The display this run is on; a frame from another display is not this run's screen. */
    private val displayId: Int,
    @Volatile private var packageName: String,
    private val runId: String,
    private val clock: () -> Long,
    /** The observation the loop should read, already captured through F2's path. */
    private val observe: () -> Observation,
    /** The stamp of what the backend holds right now, for the submit-time staleness check. */
    private val latestStamp: () -> ObservationStamp?,
    /** Refusals and accepts are both evidence; the session writes them to the run record. */
    private val onAction: (GateAction) -> Unit = {},
    /**
     * F5C item 4: the model's tool call id for the call in flight, when the adapter knows it.
     *
     * The target ref cannot be the call id: two taps on one row are two calls with one ref, and the gate's
     * at-most-once bookkeeping would see them as one. The adapter otherwise sets [currentCallId] per execution; with
     * neither the port uses its own sequence, which is unique per action too.
     */
    private val toolCallId: () -> String? = { null },
    /** Event-driven quiet-window waiter for [waitStable] and [waitFor]; default no-op when unwired. */
    private val waiter: ScreenQuietWaiter = ScreenQuietWaiter(contentVersion = { null }),
    /** The session's own launch seam; false is a refusal, never a second launcher. */
    private val launchApp: suspend (packageName: String, cold: Boolean) -> Boolean = { _, _ -> false },
    /** The installed-app list for `phone_list_apps`; empty when the host has no list. */
    private val installedApps: () -> List<Pair<String, String>> = { emptyList() },
    /** Media and event-stream backing for screenshotPng, frameGrid, OCR, checkScreen, and event waiters. */
    private val media: ScreenObservationMedia = ScreenObservationMedia(),
    /** Lightweight single-snapshot read (no multi-frame stability wait) used by `waitFor` polling. */
    private val observeLight: () -> Observation = observe,
    /**
     * Rebuilds a tree-empty read from the current frame, or null when the picture has nothing.
     *
     * Called in [snapshot]/[peek] only, after the host's empty-tree guard has let this app through; the resulting
     * observation carries [Observation.channel] = `ocr` so the gate and the send proof know its elements are pixels.
     */
    private val enrich: suspend (Observation) -> Observation? = { null },
    /** True only when this run's empty tree is expected to come from OCR; direct ports keep their old NO_VIEW. */
    private val ocrFallback: Boolean = false,
    /** The session's real receipt/ledger path, shared with its other send routes. */
    private val settleSend: ((Approval, Observation, Observation?) -> LoopResult)? = null,
    /** F13: runtime resolver for the phone's default SMS package (e.g. `com.android.mms` on vivo). */
    private val defaultSmsPackage: () -> String? = { null },
    /** F12: closes unambiguous ad/upgrade popups via [dev.pocketagent.m0c.display.PopupDismiss] through the gate. */
    private val dismissPopups: Boolean = true,
    /** F12: callback invoked only with non-blocked, non-protected, non-sensitive observations for RunRecord capture. */
    private val onSafeFrame: ((Observation) -> Unit)? = null,
    /** Set when the host's upfront launch of [packageName] failed/crashed before the loop started (counts as failure #1). */
    private val initialLaunchFailedPkg: String? = null,
    /** Consecutive launch failures/startup crashes on the same app before halting the run cleanly. */
    private val maxConsecutiveLaunchFailures: Int = MAX_CONSECUTIVE_LAUNCH_FAILURES,
    /** After a launch failure on [packageName], consecutive off-target snapshots before halting. */
    private val maxOffTargetReadsAfterLaunchFailure: Int = MAX_OFF_TARGET_READS_AFTER_LAUNCH_FAILURE,
    private val onRebind: (ApprovalEngine, String) -> Unit = { _, _ -> },
    /** T3/T1: blocks first physical dispatch onto switches, checkboxes, and sliders during read-only inspections. */
    private val readOnlyTask: Boolean = false,
    /** T4: system next-alarm reader (`AlarmManager.nextAlarmClock.triggerTime`) for post-intent verification. */
    private val readNextAlarm: (() -> Long?)? = null,
    /** T5: notifies `SendSettled` whenever a send-classified attempt fails/cancels/expires without settling. */
    private val onUnsettledSendAttempt: ((String?) -> Unit)? = null,
    private val commerceReadOnly: Boolean = false,
) : ScreenPort {

    /** One action as the gate saw it, for the run record and for a test to assert on. */
    data class GateAction(
        /** The model's tool call id (or the port's own action key when the adapter had none). */
        val toolCallId: String,
        /** The alias the model named, when the action named one. Never the device's own ref. */
        val ref: String?,
        val kind: String,
        val status: ActionStatus,
        val code: String? = null,
        val atMs: Long,
        /** The observation the action was bound to; a refusal names the one that was refused. */
        val snapshotId: String? = null,
    )

    /** One read the model may act on: its id, its frame, and the exact host elements behind its aliases. */
    private data class Issued(
        val id: String,
        val generation: Long,
        /** Every element the screen showed, in observation order (what a point is hit-tested against). */
        val elements: List<Element>,
        /** The elements the model was shown, alias → host element. Only these resolve. */
        val byAlias: Map<String, Element>,
        val frameWidth: Int,
        val frameHeight: Int,
        /** The OCR message box, for a point-based write; null on a tree read. */
        val ocrInput: Element? = null,
    )

    /** Every action this port attempted, in order. */
    val actions: MutableList<GateAction> = java.util.Collections.synchronizedList(mutableListOf())

    /**
     * What the run should do with an app when the task ends — a marker table, nothing is touched.
     *
     * F5C (c): `phone_app_after_task` is offered unconditionally by Mika's tool group, and a port that does not
     * provide this answers every call with `after_task_unavailable`. Ours did not, so the tool was advertised and
     * could never work: VD01 20261128-152547 called it at turns 4, 5 and 6 (two calls in one turn) and at turn 7
     * concluded "The app_after_task tool isn't available" — which was true, and cost the run the turns it needed to
     * finish. The marks are read by [afterTaskMarks] when the run ends; the host owns what to do with them.
     */
    override val afterTask: com.wangzan101.mika.core.uistate.AfterTaskMarks =
        com.wangzan101.mika.core.uistate.AfterTaskMarks()

    /**
     * The read the model is working on, and the only one whose aliases resolve.
     *
     * A snapshot is the identity of one look at the screen; an alias from any other look names an element of *that*
     * look, which may be a different row now. Refusing every other id is the wrong-epoch rule at its cheapest point.
     */
    @Volatile
    private var current: Issued? = null

    /** Reads this port issued, newest last — kept so a refusal can say "stale" rather than "unknown". */
    private val issued = object : LinkedHashMap<String, Issued>(16, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Issued>?): Boolean = size > ISSUED_MEMORY
    }

    private var minted = 0
    private var actionSeq = 0
    /** A new segment may reuse provider call IDs or a wall-clock tick; its journal actions still differ. */
    private val dispatchNamespace = java.util.UUID.randomUUID().toString()
    private val dispatchSequence = java.util.concurrent.atomic.AtomicLong()

    private fun nextActionId(key: String): String = "$runId-$dispatchNamespace-${dispatchSequence.incrementAndGet()}-$key"

    /**
     * The model's id for the call being executed, set by the adapter as the dispatcher starts each one
     * ([com.wangzan101.mika.core.tool.ToolDispatcher.onCallId]).
     *
     * A field rather than a lookup because the value the run wants is the loop's own, which exists only while a call
     * is executing; the constructor's [toolCallId] stays for a caller that can answer it without a dispatcher.
     */
    @Volatile
    var currentCallId: String? = null

    /**
     * CAP-2: the field the last text write went into.
     *
     * A submitting key names no element of its own, and the read the model holds was captured before the write, so
     * its `focused` flag cannot answer "which field is focused now". This is the one fact the port itself knows.
     */
    @Volatile
    private var lastTyped: Element? = null

    private fun callId(): String? = currentCallId ?: toolCallId()

    /**
     * The last action the device accepted but has not finished, if any.
     *
     * Stop reports this separately from how long the loop took to stop: an input already handed to the backend
     * cannot be recalled, and calling it part of the stop latency would hide a real action from the record.
     */
    fun inFlightAction(): GateAction? = actions.lastOrNull { it.status == ActionStatus.DISPATCHED }

    /** The generation the model's frames are stamped with; a submit must carry it or a newer one. */
    val observationGeneration: Long get() = current?.generation ?: 0L

    @Volatile
    private var lastPopupSignature: String? = null

    @Volatile
    private var lastPopupSinceMs: Long = 0L

    private var popupsClosedThisRun: Int = 0

    private val unresolvedNotInstalledPkgs = linkedSetOf<String>()
    private val interactedPkgs = mutableSetOf<String>()

    internal fun unresolvedNotInstalledPkg(): String? = unresolvedNotInstalledPkgs.lastOrNull()

    internal fun interactedWith(pkg: String): Boolean = pkg in interactedPkgs

    private fun recordAppInteraction(pkg: String) {
        unresolvedNotInstalledPkgs.remove(pkg)
        interactedPkgs.add(pkg)
    }

    private val launchFailuresByPkg = java.util.concurrent.ConcurrentHashMap<String, Int>()
    @Volatile private var lastLaunchedPkgPendingVerify: String? = null
    @Volatile private var everSawTargetInFront: Boolean = false
    @Volatile private var offTargetSnapshotsAfterLaunchFailure: Int = 0

    init {
        initialLaunchFailedPkg?.takeIf { it.isNotBlank() }?.let { pkg ->
            launchFailuresByPkg[pkg] = 1
        }
    }

    private fun recordLaunchFailureOrHalt(pkg: String, detail: String) {
        val count = launchFailuresByPkg.compute(pkg) { _, prev -> (prev ?: 0) + 1 } ?: 1
        DisplayPlanningView.logger("mika-launch-guard failure pkg=$pkg count=$count/$maxConsecutiveLaunchFailures detail=$detail")
        if (count >= maxConsecutiveLaunchFailures) {
            throw MikaHalt(MikaHostEnding.AppLaunchFailed, detail)
        }
    }

    private fun trackObservedForeground(obs: Observation, countOffTarget: Boolean) {
        val fg = foreground(obs)?.pkg
        val readable = !obs.blockedApp && obs.elements.isNotEmpty()
        if (fg != null && fg == packageName && readable) {
            everSawTargetInFront = true
            offTargetSnapshotsAfterLaunchFailure = 0
            launchFailuresByPkg.remove(fg)
        }
        val pending = lastLaunchedPkgPendingVerify
        if (pending != null) {
            if (fg == pending && readable) {
                lastLaunchedPkgPendingVerify = null
                launchFailuresByPkg.remove(pending)
                recordAppInteraction(pending)
                offTargetSnapshotsAfterLaunchFailure = 0
            } else if (countOffTarget && fg != pending) {
                lastLaunchedPkgPendingVerify = null
                recordLaunchFailureOrHalt(pending, "app_launch_crashed")
            }
        }
        if (countOffTarget &&
            packageName.isNotBlank() &&
            !everSawTargetInFront &&
            (launchFailuresByPkg[packageName] ?: 0) > 0 &&
            fg != packageName
        ) {
            offTargetSnapshotsAfterLaunchFailure++
            if (offTargetSnapshotsAfterLaunchFailure >= maxOffTargetReadsAfterLaunchFailure) {
                DisplayPlanningView.logger(
                    "mika-launch-guard halt pkg=$packageName offTargetSnapshots=$offTargetSnapshotsAfterLaunchFailure " +
                        "failures=${launchFailuresByPkg[packageName]}",
                )
                throw MikaHalt(MikaHostEnding.AppLaunchFailed, "app_launch_failed")
            }
        }
    }

    private suspend fun readForScreen(): Observation {
        suspend fun read(): Observation {
            val raw = observe()
            return SmsEvidence.withEvidence(enrich(raw) ?: raw, defaultSmsPkg = defaultSmsPackage())
        }
        fun missingOcr(obs: Observation) =
            ocrFallback && obs.windows.any { it.type == WindowType.APPLICATION } &&
                (obs.elements.isEmpty() || obs.channel != OcrObservation.CHANNEL && ObservationFacts.isWeakTreeForOcr(obs))

        var obs = read()
        if (missingOcr(obs) && !media.isProtectedCached(obs)) {
            // A back or a cold launch can leave one blank frame. Give the new window a chance to draw.
            waiter.pause(200L)
            obs = read()
        }
        if (missingOcr(obs)) {
            if (displayId != dev.pocketagent.contracts.MAIN_DISPLAY_ID && media.lastCaptureRefusal() == "vd_frame_stale") {
                throw MikaHalt(MikaHostEnding.VirtualFrameStale, "vd_frame_stale")
            }
            val ending = if (obs.windows.lastOrNull()?.pkg == WeChatConversation.PACKAGE) {
                MikaHostEnding.WeChatTree
            } else {
                MikaHostEnding.EmptyTree
            }
            throw MikaHalt(ending, "ocr_empty")
        }
        return obs
    }

    override suspend fun snapshot(): ScreenSnapshot {
        var obs = readForScreen()
        trackObservedForeground(obs, countOffTarget = true)
        if (dismissPopups && !obs.blockedApp && obs.elements.isNotEmpty() && obs.channel != OcrObservation.CHANNEL) {
            maybeDismissPopups(obs)?.let { refreshed ->
                obs = refreshed
            }
        }
        if (obs.channel == OcrObservation.CHANNEL) {
            DisplayPlanningView.logger(
                "mika-ocr display=$displayId elements=${obs.elements.size} " +
                    "titlePresent=${obs.elements.any { it.ref == "ocr:title" }} inputPresent=${obs.ocrInput != null}",
            )
        }
        val read = issue(obs)
        current = read
        if (isSafeForRecord(obs)) {
            runCatching { onSafeFrame?.invoke(obs) }
        }
        return render(obs, read)
    }

    private fun isSafeForRecord(obs: Observation): Boolean {
        if (obs.blockedApp) return false
        if (media.isProtectedCached(obs)) return false
        if (obs.elements.any { it.sensitiveField }) return false
        val pkg = foreground(obs)?.pkg
        if (pkg != null && dev.pocketagent.engine.AppBlocklist.blocked(pkg)) return false
        return true
    }

    private suspend fun maybeDismissPopups(initialObs: Observation): Observation? {
        var cur = initialObs
        var closedThisStep = 0
        var updated = false
        while (closedThisStep < dev.pocketagent.m0c.display.PopupDismiss.MAX_PER_STEP &&
            popupsClosedThisRun < dev.pocketagent.m0c.display.PopupDismiss.MAX_PER_RUN
        ) {
            if (cur.blockedApp || cur.elements.isEmpty()) break
            val sig = ObservationFacts.screenSignature(cur)
            val now = clock()
            if (sig != lastPopupSignature) {
                lastPopupSignature = sig
                lastPopupSinceMs = now
                break
            }
            val stillForMs = (now - lastPopupSinceMs).coerceAtLeast(0L)
            val outcome = dev.pocketagent.m0c.display.PopupDismiss.decide(
                controls = cur.elements.map { el ->
                    dev.pocketagent.m0c.display.PopupDismiss.Control(
                        label = el.label.orEmpty(),
                        clickable = el.actionable,
                        enabled = el.enabled,
                    )
                },
                stillForMillis = stillForMs,
                closedThisStep = closedThisStep,
                closedThisRun = popupsClosedThisRun,
            )
            if (outcome !is dev.pocketagent.m0c.display.PopupDismiss.Outcome.Close) break
            val targetEl = cur.elements.firstOrNull { el ->
                el.actionable && el.enabled && el.label?.trim() == outcome.label.trim()
            } ?: break
            val window = foreground(cur) ?: break
            val request = ActionRequest(
                actionId = nextActionId("popup"),
                toolCallId = callId() ?: "popup-dismiss",
                observationGeneration = cur.generation,
                target = ActionTarget(
                    ref = targetEl.ref,
                    pkg = window.pkg,
                    windowId = window.windowId,
                    windowType = window.type,
                    role = targetEl.role,
                    label = targetEl.label,
                    displayId = displayId,
                ),
                params = ActionParams.Tap,
                deadline = clock() + ACTION_DEADLINE_MS,
            )
            val flow = runCatching { engine.submit(request) }.getOrNull() ?: break
            if (flow.action.status != ActionStatus.COMPLETED && flow.action.status != ActionStatus.DISPATCHED) break
            closedThisStep++
            popupsClosedThisRun++
            updated = true
            val rawNext = observe()
            cur = SmsEvidence.withEvidence(enrich(rawNext) ?: rawNext, defaultSmsPkg = defaultSmsPackage())
            lastPopupSignature = ObservationFacts.screenSignature(cur)
            lastPopupSinceMs = clock()
        }
        return cur.takeIf { updated }
    }

    /**
     * A read that does not renumber (Mika's own rule for `peek`: 「读一屏但不登记编号」).
     *
     * Minting a new snapshotId here would make the observation the model is holding stale a moment after it was
     * issued, and every real tap would be refused for a frame the model never saw: `ScreenSession` peeks before each
     * action and on every effect check. Elements therefore keep the alias they were issued under; a control that
     * appeared since is shown under its host ref, which resolves to nothing and is refused if named.
     */
    override suspend fun peek(): ScreenSnapshot {
        val obs = readForScreen()
        trackObservedForeground(obs, countOffTarget = false)
        val existing = current
        val read = if (existing != null) {
            existing
        } else {
            if (obs.channel == OcrObservation.CHANNEL) {
                DisplayPlanningView.logger(
                    "mika-ocr display=$displayId elements=${obs.elements.size} " +
                        "title=${obs.elements.firstOrNull { it.ref == "ocr:title" }?.label ?: "none"} " +
                        "input=${obs.ocrInput?.label ?: "none"}",
                )
            }
            issue(obs).also { issuedRead ->
                current = issuedRead
                if (isSafeForRecord(obs)) {
                    runCatching { onSafeFrame?.invoke(obs) }
                }
            }
        }
        return render(obs, read)
    }

    /** Single lightweight snapshot without renumbering or multi-frame stability polling (for `waitFor` loops). */
    private fun peekLight(): ScreenSnapshot {
        val obs = observeLight()
        val read = current ?: issue(obs)
        return render(obs, read)
    }

    override suspend fun screenshotPng(): ByteArray? = media.screenshotPng(observeLight())

    override suspend fun isProtected(): Boolean = media.isProtected(observeLight())

    override suspend fun frameGrid(): com.wangzan101.mika.core.visual.FrameGrid? = media.frameGrid(observeLight())

    override suspend fun readVisibleText(): List<com.wangzan101.mika.core.uistate.VisibleTextLine>? {
        val obs = observe()
        val read = current
        return media.readVisibleText(obs, read?.frameWidth ?: 0, read?.frameHeight ?: 0)
    }

    override suspend fun checkScreen(): com.wangzan101.mika.core.uistate.ScreenCheck = media.checkScreen(observe())

    override suspend fun awaitChange(timeoutMs: Long): Boolean = media.awaitChange(timeoutMs)

    override suspend fun nextEvent(
        kind: String,
        packageName: String?,
        timeoutMs: Long,
    ): com.wangzan101.mika.core.uistate.ScreenEvent? = media.nextEvent(kind, packageName, timeoutMs)

    override suspend fun watchEvents(
        kind: String,
        packageName: String?,
        durationMs: Long,
        maxEvents: Int,
    ): List<com.wangzan101.mika.core.uistate.ScreenEvent> = media.watchEvents(kind, packageName, durationMs, maxEvents)

    override suspend fun tapRef(ref: String, snapshotId: String): ActionResult {
        val resolved = when (val res = resolveElementForAction(ref, "tap", snapshotId)) {
            is ElementResolution.Refused -> return res.result
            is ElementResolution.Found -> res.resolved
        }
        val target = resolved.element.takeIf { it.actionable }
            ?: clickableAncestorFor(resolved.read, resolved.element)
            ?: return refuse(ref, "tap", "element_not_actionable", snapshotId)
        if (readOnlyTask) {
            ReadOnlyTaskPolicy.tapRefusal(
                allElements = resolved.read.elements,
                resolvedElement = resolved.element,
                target = target,
                tapPoint = centreX(resolved.element) to centreY(resolved.element),
            )?.let { blocked ->
                return refuseWithHint(ref, "tap", blocked.code, blocked.hint, snapshotId)
            }
        }
        // A pixel-only row has no platform node behind it: the action must be a coordinate tap at its centre.
        val params = if (target.ref.startsWith(OcrObservation.REF_PREFIX)) {
            if (resolved.read.ocrInput?.let { pointInside(it, centreX(target), centreY(target)) } == true) {
                lastTyped = resolved.read.ocrInput
            }
            ActionParams.TapAt(centreX(target), centreY(target))
        } else {
            ActionParams.Tap
        }
        val beforeObs = observeLight()
        val (flow, firstResult) = submitWithFlow(target, ref, "tap", params, resolved.read)
        val finalResult = maybeFallbackTapAt(
            beforeObs = beforeObs,
            beforeSig = resolved.beforeSig,
            target = target,
            resolvedElement = resolved.element,
            ref = ref,
            read = resolved.read,
            flow = flow,
            firstResult = firstResult,
            tapX = centreX(target),
            tapY = centreY(target),
        )
        return withRelocation(finalResult, resolved.relocatedTo)
    }

    /**
     * F5C item 2 + Gap #9: a point tap, in the frame the observation advertised.
     *
     * The point is hit-tested against the read the model was given and becomes a tap on the smallest actionable
     * element containing it; when it lands inside a non-actionable child (e.g. an overhanging TextView or nested
     * path node), it resolves to that child's nearest clickable ancestor before refusing `point_not_addressable`.
     *
     * Non-sensitive controls that silently swallow `ACTION_CLICK` (e.g. JD home search bar reporting `true` while
     * leaving the page untouched) automatically fall back to a coordinate touch at `(x, y)` through the same gate.
     */
    override suspend fun tapXY(x: Int, y: Int): ActionResult {
        val read = current ?: return refused("point_not_addressable", null)
        val beforeObs = observeLight()
        val liveRead = Issued(
            id = read.id,
            generation = beforeObs.generation,
            elements = exposed(beforeObs),
            byAlias = read.byAlias,
            frameWidth = read.frameWidth,
            frameHeight = read.frameHeight,
        )
        val hit = clickableTargetAt(read, x, y)
        if (hit == null) {
            // If a control moved under (x, y) since [read] was issued (e.g. IME adjustResize shifted the composer
            // during a peek), never blind-click the unissued layout — tell the model its snapshot is stale.
            if (clickableTargetAt(liveRead, x, y) != null) {
                return refused("snapshot_stale", read.id)
            }
            return refused("point_not_addressable", read.id)
        }
        if (readOnlyTask) {
            ReadOnlyTaskPolicy.tapRefusal(
                allElements = read.elements,
                resolvedElement = hit,
                target = hit,
                tapPoint = x to y,
            )?.let { blocked ->
                return refuseWithHint(null, "tap", blocked.code, blocked.hint, read.id)
            }
        }
        // An OCR row is a picture of words, not a node: submit the point the model actually tapped. The gate still
        // classifies what sits under it (including a send label -> a send card), and the input layer injects a touch.
        if (hit.ref.startsWith(OcrObservation.REF_PREFIX)) {
            if (read.ocrInput?.let { pointInside(it, x, y) } == true) lastTyped = read.ocrInput
            return submit(hit, null, "tap", ActionParams.TapAt(x, y), read)
        }
        // Prevent TOCTOU layout shift where IME/popup moved a different control (e.g. Send) onto [hit]'s old point.
        val liveHit = clickableTargetAt(liveRead, x, y)
        if (liveHit != null && (
                liveHit.pkg != hit.pkg ||
                    liveHit.windowId != hit.windowId ||
                    liveHit.ref != hit.ref ||
                    liveHit.role != hit.role ||
                    liveHit.label != hit.label
                )
        ) {
            return refused("target_identity_changed", read.id)
        }
        if (readOnlyTask) {
            if (liveHit == null) return refused("snapshot_stale", read.id)
            ReadOnlyTaskPolicy.tapRefusal(liveRead.elements, liveHit, liveHit, x to y)?.let { blocked ->
                return refuseWithHint(null, "tap", blocked.code, blocked.hint, read.id)
            }
        }
        val beforeSig = ObservationFacts.screenSignature(beforeObs)
        // Submitted as an element tap: the gate judges a named element, which is the thing the point landed on.
        val (flow, firstResult) = submitWithFlow(hit, null, "tap", ActionParams.Tap, read)
        return maybeFallbackTapAt(
            beforeObs = beforeObs,
            beforeSig = beforeSig,
            target = hit,
            resolvedElement = hit,
            ref = null,
            read = read,
            flow = flow,
            firstResult = firstResult,
            tapX = x,
            tapY = y,
        )
    }

    /**
     * Gap #9 + RFIX P0 #2 + vivo JD search-bar fix: when a non-sensitive `ACTION_CLICK` claims success without
     * causing a real page/target transition (even if an unrelated home carousel/banner flickered and changed the
     * full-screen signature), fall back once to a real coordinate touch at ([tapX], [tapY]) through [ApprovalEngine].
     *
     * Security invariant: sensitive actions (`flow?.approval != null`) NEVER fall back to coordinate touch.
     */
    private suspend fun maybeFallbackTapAt(
        beforeObs: Observation,
        beforeSig: String,
        target: Element,
        resolvedElement: Element,
        ref: String?,
        read: Issued,
        flow: FlowResult?,
        firstResult: ActionResult,
        tapX: Int,
        tapY: Int,
    ): ActionResult {
        if (firstResult !is ActionResult.Ok ||
            flow?.approval != null ||
            flow?.action?.reason != "accessibility_click"
        ) {
            return firstResult
        }
        // RFIX P0 #2 safety invariant: toggle/checkable/selected controls (and parent preference rows carrying
        // a non-actionable child switch) must NEVER emit a second coordinate TapAt fallback that could double-flip
        // a slow or in-place switch. Instead, read back the live state and report changed = false when swallowed
        // so Mika's loop marks NoEffect and lets the model retry with an alternate strategy.
        val delegatedToggleChildren = read.elements.filter { child ->
            child !== target &&
                child.visible &&
                !child.actionable &&
                isToggleLike(child) &&
                clickableAncestorFor(read, child)?.ref == target.ref
        }
        val toggleTargets = buildList {
            if (isToggleLike(target)) add(target)
            if (resolvedElement !== target && isToggleLike(resolvedElement)) add(resolvedElement)
            delegatedToggleChildren.forEach { child ->
                if (none { it.ref == child.ref && it.windowId == child.windowId }) add(child)
            }
        }
        if (toggleTargets.isNotEmpty()) {
            var afterObs = observeLight()
            var changed = hasMeaningfulTapEffect(beforeObs, beforeSig, afterObs, target) ||
                toggleTargets.any { toggleStateChanged(it, exposed(afterObs)) }
            var look = 0
            while (!changed && look < T3_TOGGLE_READBACK_LOOKS) {
                waiter.pause(TAP_FALLBACK_LOOK_MS)
                afterObs = observeLight()
                changed = hasMeaningfulTapEffect(beforeObs, beforeSig, afterObs, target) ||
                    toggleTargets.any { toggleStateChanged(it, exposed(afterObs)) }
                look++
            }
            return firstResult.copy(changed = changed)
        }
        var afterObs = observeLight()
        var effective = hasMeaningfulTapEffect(beforeObs, beforeSig, afterObs, target)
        var look = 0
        while (!effective && look < TAP_FALLBACK_LOOKS) {
            waiter.pause(TAP_FALLBACK_LOOK_MS)
            afterObs = observeLight()
            effective = hasMeaningfulTapEffect(beforeObs, beforeSig, afterObs, target)
            look++
        }
        if (effective) return firstResult
        val afterElements = exposed(afterObs)
        val fallbackRead = Issued(
            id = read.id,
            generation = afterObs.generation,
            elements = afterElements,
            byAlias = read.byAlias,
            frameWidth = read.frameWidth,
            frameHeight = read.frameHeight,
        )
        return submit(
            target,
            ref,
            "tap_fallback",
            ActionParams.TapAt(tapX, tapY),
            fallbackRead,
            keySuffix = ":fallback",
        )
    }

    /**
     * Distinguishes real navigation/focus/target activation from dynamic background noise (home carousels, ads,
     * countdown timers) that mutates the full-screen signature while the tapped control stayed dead on screen.
     */
    internal fun hasMeaningfulTapEffect(
        beforeObs: Observation,
        beforeSig: String,
        afterObs: Observation,
        target: Element,
    ): Boolean {
        val beforeFg = foreground(beforeObs)
        val afterFg = foreground(afterObs)
        if (beforeFg?.pkg != afterFg?.pkg || beforeFg?.windowId != afterFg?.windowId) return true
        val afterElements = exposed(afterObs)
        if (afterElements.isEmpty()) return true
        // Fast path: if the full-screen signature did not change at all, nothing moved.
        val sigChanged = ObservationFacts.screenSignature(afterObs) != beforeSig
        // Newly opened/focused text editor (e.g. tapping a fake search bar opened an EditText or raised focus).
        val beforeFocusedEdits = exposed(beforeObs)
            .filter { it.visible && it.focused && it.role == ElementRole.EDIT_TEXT }
            .mapTo(HashSet()) { it.ref }
        val newFocusedEdit = afterElements.any {
            it.visible && it.focused && it.role == ElementRole.EDIT_TEXT && it.ref !in beforeFocusedEdits
        }
        if (newFocusedEdit) return true
        // If the tapped target disappeared, moved, became focused, or changed state/label, the click took effect.
        val sameTargetStillSitting = afterElements.any { sameElementUnchanged(target, it) }
        if (!sameTargetStillSitting) return true
        if (!sigChanged) return false
        // Target is still sitting unchanged in the same window while the screen signature drifted (e.g. JD home
        // carousel/recommendations refreshed). Treat as effective ONLY if the bulk of the page actually replaced
        // itself (e.g. in-window tab switch), not a minor carousel/ad update.
        val beforeKeys = exposed(beforeObs).filter { it.visible }.mapTo(HashSet()) { elementStructureKey(it) }
        if (beforeKeys.isEmpty()) return true
        val afterKeys = afterElements.filter { it.visible }.mapTo(HashSet()) { elementStructureKey(it) }
        val common = afterKeys.count { it in beforeKeys }
        val overlap = common.toDouble() / maxOf(beforeKeys.size, afterKeys.size).coerceAtLeast(1)
        return overlap < TAP_SAME_PAGE_OVERLAP_THRESHOLD
    }

    private fun elementStructureKey(e: Element): String =
        "${e.ref}|${e.role.name}|${e.label.orEmpty()}|${e.bounds.left},${e.bounds.top},${e.bounds.right},${e.bounds.bottom}"

    /** Gap #10: double-tap by ref, with relocation and clickable-ancestor resolution, gated through ApprovalEngine. */
    override suspend fun doubleTapRef(ref: String, snapshotId: String): ActionResult {
        val resolved = when (val res = resolveElementForAction(ref, "double_tap", snapshotId)) {
            is ElementResolution.Refused -> return res.result
            is ElementResolution.Found -> res.resolved
        }
        val target = resolved.element.takeIf { it.actionable }
            ?: clickableAncestorFor(resolved.read, resolved.element)
            ?: return refuse(ref, "double_tap", "element_not_actionable", snapshotId)
        if (readOnlyTask) {
            ReadOnlyTaskPolicy.tapRefusal(
                allElements = resolved.read.elements,
                resolvedElement = resolved.element,
                target = target,
                tapPoint = centreX(resolved.element) to centreY(resolved.element),
            )?.let { blocked ->
                return refuseWithHint(ref, "double_tap", blocked.code, blocked.hint, snapshotId)
            }
        }
        val result = submit(target, ref, "double_tap", ActionParams.DoubleTap, resolved.read)
        return withRelocation(result, resolved.relocatedTo)
    }

    /** Gap #10: double-tap by pixel coordinate, resolving to the clickable target and gated through ApprovalEngine. */
    override suspend fun doubleTapXY(x: Int, y: Int): ActionResult {
        val read = current ?: return refused("point_not_addressable", null)
        val live = observeLight()
        val liveRead = Issued(
            id = read.id,
            generation = live.generation,
            elements = exposed(live),
            byAlias = read.byAlias,
            frameWidth = read.frameWidth,
            frameHeight = read.frameHeight,
        )
        val hit = clickableTargetAt(read, x, y)
        if (hit == null) {
            if (clickableTargetAt(liveRead, x, y) != null) return refused("snapshot_stale", read.id)
            return refused("point_not_addressable", read.id)
        }
        val liveHit = clickableTargetAt(liveRead, x, y) ?: return refused("snapshot_stale", read.id)
        if (!sameAliasTarget(hit, liveHit)) return refused("target_identity_changed", read.id)
        if (readOnlyTask) {
            ReadOnlyTaskPolicy.tapRefusal(
                allElements = liveRead.elements,
                resolvedElement = liveHit,
                target = liveHit,
                tapPoint = x to y,
            )?.let { blocked ->
                return refuseWithHint(null, "double_tap", blocked.code, blocked.hint, read.id)
            }
        }
        return submit(liveHit, null, "double_tap", ActionParams.DoubleTap, read)
    }

    override suspend fun typeAt(x: Int, y: Int, text: String): ActionResult {
        val tapped = tapXY(x, y)
        if (tapped !is ActionResult.Ok) return tapped
        // Tapping a fake search bar (e.g. JD / PDD home bar) often opens a dedicated search page with a newly
        // focused EditText. Poll lightly until the real editor appears so we type as soon as it is ready.
        val (refreshed, focusedField) = awaitEditableFieldAfterTap()
        if (focusedField != null) {
            return submitType(focusedField, null, text, refreshed)
        }
        return typeText(null, refreshed.id, text)
    }

    override suspend fun typeText(ref: String?, snapshotId: String?, text: String): ActionResult {
        val read = lookup(snapshotId ?: current?.id) ?: return refused(unknownSnapshot(snapshotId), snapshotId)
        val element = if (ref != null) {
            read.byAlias[ref] ?: return refuse(ref, "type", "ref_not_in_observation", read.id)
        } else {
            // Mika's point-based `typeAt` taps first, then asks for the focused field. On an OCR read the focused
            // field is the bottom line the tap just selected, not a node that does not exist.
            lastTyped ?: read.ocrInput
                ?: findEditableField(read)
                ?: return refused("no_focused_field", read.id)
        }
        // Fake search bars (clickable TextView/container on home pages like JD/PDD) are not EditText themselves:
        // tapping them through the normal gate opens the real search input page with a focused EditText.
        if (ref != null &&
            !element.ref.startsWith(OcrObservation.REF_PREFIX) &&
            element.role != ElementRole.EDIT_TEXT &&
            element.actionable
        ) {
            val tapResult = tapRef(ref, read.id)
            if (tapResult !is ActionResult.Ok) return tapResult
            val (refreshed, openedField) = awaitEditableFieldAfterTap()
            if (openedField != null) {
                return submitType(openedField, null, text, refreshed)
            }
            // If tapping did not open a dedicated EditText (e.g. custom editable widget), fall through to SetText.
        }
        if (readOnlyTask) {
            ReadOnlyTaskPolicy.typeRefusal(element)?.let { blocked ->
                return refuseWithHint(ref, "type", blocked.code, blocked.hint, read.id)
            }
        }
        return submitType(element, ref, text, read)
    }

    private suspend fun awaitEditableFieldAfterTap(): Pair<Issued, Element?> {
        var latestObs = observeLight()
        var refreshed = issue(latestObs).also { current = it }
        var field = findEditableField(refreshed)
        var look = 0
        while (field == null && look < FAKE_INPUT_FOCUS_LOOKS) {
            kotlinx.coroutines.delay(FAKE_INPUT_FOCUS_POLL_MS)
            latestObs = observeLight()
            refreshed = issue(latestObs).also { current = it }
            field = findEditableField(refreshed)
            look++
        }
        return refreshed to field
    }

    private fun findEditableField(read: Issued): Element? =
        read.elements.firstOrNull { it.visible && it.focused && it.role == ElementRole.EDIT_TEXT }
            ?: read.elements.firstOrNull { it.visible && it.searchField && it.role == ElementRole.EDIT_TEXT }
            ?: read.elements.filter { it.visible && it.role == ElementRole.EDIT_TEXT }.singleOrNull()

    private suspend fun submitType(element: Element, ref: String?, text: String, read: Issued): ActionResult {
        val params = if (element.ref.startsWith(OcrObservation.REF_PREFIX)) {
            ActionParams.SetTextAt(centreX(element), centreY(element), text)
        } else {
            ActionParams.SetText(text)
        }
        val result = submit(element, ref, "type", params, read)
        // A write the gate refused did not reach the screen; one the device accepted (even if its own read-back
        // could not prove it) did. Only the former must not be offered as an Enter target.
        if (result !is ActionResult.Failed || result.reason == "text_not_landed") lastTyped = element
        if (params is ActionParams.SetTextAt && result !is ActionResult.Failed) {
            // The paste command is not proof. Read the picture again: the draft must be visible where the model
            // typed, or the next step (Send) has words that were never in the box.
            if (!ocrTextLanded(text)) return ActionResult.Failed(
                "text_not_landed",
                dev.pocketagent.agent.mika.GateFailureMessages.hintFor("text_not_landed"),
            )
        }
        return result
    }

    /**
     * Clear a field.
     *
     * CAP-2 addendum (G1 gap #2): `ref = null` is Mika's "the focused field" — `ScreenPort.clearAt` calls
     * `tapXY` then `clearText(null, null)`, and refusing it meant a point-based clear could never work. The
     * focused editor of the read the model is looking at is the field; with none focused the refusal is typed.
     */
    override suspend fun clearText(ref: String?, snapshotId: String?): ActionResult {
        val read = lookup(snapshotId ?: current?.id) ?: return refused(unknownSnapshot(snapshotId), snapshotId)
        val element = if (ref != null) {
            read.byAlias[ref] ?: return refuse(ref, "clear", "ref_not_in_observation", read.id)
        } else {
            lastTyped ?: read.ocrInput
                ?: read.elements.firstOrNull { it.focused && it.role == ElementRole.EDIT_TEXT }
                ?: return refused("no_focused_field", read.id)
        }
        if (readOnlyTask) {
            ReadOnlyTaskPolicy.clearRefusal(element)?.let { blocked ->
                return refuseWithHint(ref, "clear", blocked.code, blocked.hint, read.id)
            }
        }
        val params = if (element.ref.startsWith(OcrObservation.REF_PREFIX)) {
            ActionParams.SetTextAt(centreX(element), centreY(element), "")
        } else {
            ActionParams.SetText("")
        }
        val result = submit(element, ref, "clear", params, read)
        if (params is ActionParams.SetTextAt && result !is ActionResult.Failed && !ocrTextLanded("")) {
            return ActionResult.Failed(
                "text_not_landed",
                dev.pocketagent.agent.mika.GateFailureMessages.hintFor("text_not_landed"),
            )
        }
        return result
    }

    override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean): ActionResult {
        val requested = snapshotId ?: current?.id
        val read = lookup(requested) ?: return refused(unknownSnapshot(snapshotId), snapshotId)
        val named = ref?.let { r -> read.byAlias[r] ?: return refuse(r, "scroll", "ref_not_in_observation", read.id) }
        // Unlike the old first-scrollable pick, a bar or a horizontal carousel must not win over the list the
        // owner is actually looking at: choose the largest visible vertical scrollable. If there is none, the
        // touch path is the same fallback Mika's ScrollTools uses.
        val target = named ?: read.elements
            .filter {
                // A vertical viewport is usually wider than it is tall (it spans the phone width), while a
                // horizontal carousel is a thin strip. The half-width rule keeps a full-width list and drops the
                // strip; a node with an explicit direction is not available in the observation contract.
                it.visible && it.scrollable &&
                    (it.bounds.bottom - it.bounds.top) >= (it.bounds.right - it.bounds.left) / 2
            }
            .maxByOrNull { (it.bounds.right - it.bounds.left).toLong() * (it.bounds.bottom - it.bounds.top) }
        if (target == null) {
            if (read.frameWidth <= 0 || read.frameHeight <= 0) return refused("no_scrollable_target", read.id)
            val x = read.frameWidth / 2
            val (fromY, toY) = if (down) {
                (read.frameHeight * 3 / 4) to (read.frameHeight / 4)
            } else {
                (read.frameHeight / 4) to (read.frameHeight * 3 / 4)
            }
            return swipe(x, fromY, x, toY, 400L)
        }
        val result = submit(target, ref, "scroll", ActionParams.Scroll(if (down) "forward" else "backward"), read)
        // RFIX P2 #8: ACTION_SCROLL_* returning false can mean either true end-of-list OR a custom/non-standard
        // scrollable view. Try one coordinate swipe across the container before reporting atEnd (changed = false).
        if (result is ActionResult.Failed && result.reason == "scroll_failed") {
            val beforeSig = ObservationFacts.screenSignature(observeLight())
            val boxWidth = target.bounds.right - target.bounds.left
            val boxHeight = target.bounds.bottom - target.bounds.top
            val (x, fromY, toY) = if (boxWidth > 0 && boxHeight > 40) {
                val cx = centreX(target)
                val pad = (boxHeight / 5).coerceAtLeast(10)
                val topY = target.bounds.top + pad
                val botY = target.bounds.bottom - pad
                if (down) Triple(cx, botY, topY) else Triple(cx, topY, botY)
            } else if (read.frameWidth > 0 && read.frameHeight > 0) {
                val cx = read.frameWidth / 2
                if (down) Triple(cx, read.frameHeight * 3 / 4, read.frameHeight / 4)
                else Triple(cx, read.frameHeight / 4, read.frameHeight * 3 / 4)
            } else {
                return ActionResult.Ok(changed = false)
            }
            val swipeResult = swipe(x, fromY, x, toY, 400L)
            if (swipeResult is ActionResult.Failed) return swipeResult
            val afterSig = ObservationFacts.screenSignature(observeLight())
            return ActionResult.Ok(changed = afterSig != beforeSig)
        }
        return result
    }

    /**
     * A swipe names two points and no element.
     *
     * Kept refused: the host models a swipe as its own kind and judges it by the point the finger lands on, and
     * turning a refused gesture into a submitted one is a widening of what the loop can do that this task does not
     * cover. `phone_gesture` (multi-point paths) reaches the same place.
     *
     * F5C item 3: its own code, not `point_not_addressable`. Sharing that string with [tapXY] is what misled the
     * model on VD01 20261128-144751 turn 11: it had tapped a point and been told `point_not_addressable`, then
     * wrote "scrolling failed earlier with point_not_addressable" and reached for a swipe — the refusal of a
     * *gesture* read as the refusal of a *scroll*. A tool that cannot do something says which tool cannot.
     */
    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): ActionResult {
        if (readOnlyTask) {
            val elems = exposed(observeLight())
            ReadOnlyTaskPolicy.swipeRefusal(elems, x1, y1)?.let { blocked ->
                return refuseWithHint(null, "swipe", blocked.code, blocked.hint, current?.id)
            }
        }
        return submitGlobal(
            "swipe",
            ActionParams.Swipe(fromX = x1, fromY = y1, toX = x2, toY = y2, durationMs = durationMs),
        )
    }

    /**
     * One or two simultaneous paths. The host action model has one path, so a one-path gesture is that swipe; a
     * two-path gesture is refused explicitly rather than silently folded into one finger.
     */
    override suspend fun gesture(paths: List<List<Pair<Int, Int>>>, durationMs: Long): ActionResult {
        if (paths.size != 1) return refused("multi_touch_unsupported", current?.id)
        val points = paths.single()
        if (points.size < 2) return refused("gesture_not_addressable", current?.id)
        return swipe(points.first().first, points.first().second, points.last().first, points.last().second, durationMs)
    }

    /** The engine this port currently submits through. */
    fun currentEngine(): ApprovalEngine = engine

    /**
     * F5C item 3 + Gap #10: back, through `ActionParams.Back`, falling back to an on-screen back/up affordance
     * ([BackAffordance.find]) when global back is swallowed (screen unchanged) or unavailable. The fallback tap
     * still submits through [ApprovalEngine], so it can never bypass approval or the stop latch.
     */
    override suspend fun back(): ActionResult {
        val beforeObs = observeLight()
        val beforeSig = ObservationFacts.screenSignature(beforeObs)
        val (flow, firstResult) = submitGlobalWithFlow("back", ActionParams.Back, beforeObs)
        if (flow?.action?.reason == "stopped") return firstResult
        val afterObs = observeLight()
        val swallowed = (firstResult is ActionResult.Ok && ObservationFacts.screenSignature(afterObs) == beforeSig) ||
            (firstResult is ActionResult.Failed && firstResult.reason == "back_unavailable")
        if (!swallowed) return firstResult
        val backTarget = findBackAffordance(afterObs) ?: return firstResult
        if (readOnlyTask) {
            ReadOnlyTaskPolicy.tapRefusal(exposed(afterObs), backTarget, backTarget)?.let { blocked ->
                return refuseWithHint(null, "back_fallback", blocked.code, blocked.hint, current?.id)
            }
        }
        val baseRead = current ?: issue(afterObs).also { current = it }
        val fallbackRead = Issued(
            id = baseRead.id,
            generation = afterObs.generation,
            elements = exposed(afterObs),
            byAlias = baseRead.byAlias,
            frameWidth = baseRead.frameWidth,
            frameHeight = baseRead.frameHeight,
        )
        return submit(backTarget, null, "back_fallback", ActionParams.Tap, fallbackRead, keySuffix = ":fallback")
    }

    /**
     * Review #3 (c): after a launch moved the run to [pkg], submit through the engine built for that app.
     *
     * The old engine's targetPackage and recipientRef describe the app the run left; keeping it is how a send in
     * the new app is judged against the old one. The issued alias/read table is cleared because every alias and
     * generation belonged to the old engine's observation backend.
     */
    fun rebind(next: ApprovalEngine, pkg: String) {
        onRebind(next, pkg)
        engine = next
        packageName = pkg
        current = null
        issued.clear()
        media.invalidateFrameCache()
    }

    /**
     * One key press.
     *
     * A key that **submits** (Enter, Search) sends whatever is focused, so the gate refuses a bare one by name
     * (`key_submit_needs_field`): there is no element an approval could be bound to. The engine already models the
     * correct shape — an [ActionParams.EditorAction] on the field the text went into (`DisplayAgentStep.kt:1349`) —
     * and the device layer turns it into a tap on the keyboard's own action key (or, when the IME is not shown, the
     * same ENTER press the old loop makes). This port binds it to the focused editable field of the read the model
     * is looking at, or failing that to the field the last write went into, and only refuses when there is no such
     * field at all. Approval is unchanged: the gate classifies an editor action as `IME_SUBMIT` and asks the
     * authenticator (hands-off still only covers what the send guard does not call a send).
     *
     * Measured: Messages 20261129-095514 typed the recipient and then `phone_press_key` Enter was refused, so the
     * run could not confirm the recipient and ended "not done"; Chrome 20261129-094931 typed the URL and its Enter
     * was refused as well. Mika's own `phone_type_text` calls this for `pressEnter`, so the refusal also made that
     * argument dead on this path.
     */
    override suspend fun pressKey(keyCode: Int): ActionResult {
        // A key on a display that is gone (or an app whose process closed) has nowhere to land. Saying which of the
        // two it is costs one read and stops the model from pressing Enter into a screen that does not exist.
        val screenProblem = media.unreadableCode(observe())
        if (screenProblem == "display_lost" || screenProblem == "app_process_gone" ||
            screenProblem == "escaped_to_main" || screenProblem == "blocked_app" ||
            screenProblem == "screenshot_secure"
        ) {
            return refused(screenProblem, null)
        }
        val spec = KeySpec.of(keyCode)
        if (spec == null || !spec.submits) {
            if (readOnlyTask) {
                ReadOnlyTaskPolicy.keyRefusal(keyCode, focusedField = null)?.let { blocked ->
                    return refuseWithHint(null, "key", blocked.code, blocked.hint, current?.id)
                }
            }
            return submitGlobal("key", ActionParams.Key(keyCode))
        }
        val read = current ?: return refused("key_submit_needs_field", null)
        val typed = lastTyped
        val field = read.elements.firstOrNull { it.role == ElementRole.EDIT_TEXT && it.focused }
            ?: typed?.let { t -> read.elements.firstOrNull { it.ref == t.ref && it.pkg == t.pkg && it.windowId == t.windowId } }
            ?: return refused("key_submit_needs_field", read.id)
        if (readOnlyTask) {
            ReadOnlyTaskPolicy.keyRefusal(keyCode, focusedField = field)?.let { blocked ->
                return refuseWithHint(null, "editor", blocked.code, blocked.hint, read.id)
            }
        }
        return submit(field, null, "editor", ActionParams.EditorAction(spec.wire), read)
    }

    /**
     * A launch is not an input event, so it does not go through this port's gate.
     *
     * The host supplies its own launcher seam (`EngineSession.openAppDuringRun`), which applies the blocklist,
     * approved-package and installed-app rules. This adapter only calls it; a failure is typed here, not disguised
     * as an input. An already-front app is a no-op so a single-app run does not waste a turn.
     */
    override suspend fun openApp(packageName: String, cold: Boolean): ActionResult {
        if (packageName.isBlank()) return ActionResult.Failed("invalid_package", GateFailureMessages.hintFor("invalid_package"))
        if (dev.pocketagent.engine.AppBlocklist.blocked(packageName)) {
            return ActionResult.Failed("blocked_app", GateFailureMessages.hintFor("blocked_app"))
        }
        val installed = installedApps()
        if (installed.isNotEmpty() && installed.none { it.first == packageName }) {
            unresolvedNotInstalledPkgs.add(packageName)
            interactedPkgs.remove(packageName)
            return ActionResult.Failed("app_not_installed", GateFailureMessages.hintFor("app_not_installed"))
        }
        val window = foreground(observe())
        if (!cold && window?.pkg == packageName) {
            launchFailuresByPkg.remove(packageName)
            recordAppInteraction(packageName)
            return ActionResult.Ok(changed = null)
        }
        return if (launchApp(packageName, cold)) {
            media.invalidateFrameCache()
            lastLaunchedPkgPendingVerify = packageName
            ActionResult.Ok(changed = null)
        } else {
            recordLaunchFailureOrHalt(packageName, "app_launch_failed")
            // MSP V-04: the host already tried app options then the shell; a refusal here is the system's.
            ActionResult.Failed("launch_blocked_by_system", GateFailureMessages.hintFor("launch_blocked_by_system"))
        }
    }

    override suspend fun waitStable(timeoutMs: Long): Boolean =
        waiter.waitStable(timeoutMs.coerceAtMost(MAX_WAIT_STABLE_MS))

    override suspend fun waitFor(condition: String, value: String?, timeoutMs: Long): Boolean =
        waiter.waitFor(
            condition = condition,
            value = value,
            timeoutMs = timeoutMs,
            peek = ::peekLight,
            hasActivity = { wanted ->
                val obs = observeLight()
                !obs.blockedApp && obs.windows.any { w ->
                    w.activity?.contains(wanted, ignoreCase = true) == true ||
                        w.pkg.contains(wanted, ignoreCase = true)
                }
            },
        )

    override suspend fun listApps(): List<Pair<String, String>> = installedApps()

    // Gap #4 hygiene: these methods are still default `unsupported` in this port. Do not advertise tools that can
    // only fail; launch/list/open-link are either implemented above or gated by the host's own flags.
    override val supportsSystemActions: Boolean get() = true // V-28: systemAction below
    override val supportsSetWheel: Boolean get() = false
    override val supportsSystemCommand: Boolean get() = false
    override val supportsShareText: Boolean get() = true

    override suspend fun shareText(packageName: String, text: String): ActionResult {
        if (packageName.isBlank()) {
            return ActionResult.Failed("invalid_package", GateFailureMessages.hintFor("invalid_package"))
        }
        if (dev.pocketagent.engine.AppBlocklist.blocked(packageName)) {
            return ActionResult.Failed("blocked_app", GateFailureMessages.hintFor("blocked_app"))
        }
        val intent = dev.pocketagent.sysintent.SystemIntent.ShareText(packageName, text)
        if (dev.pocketagent.sysintent.SystemIntents.targetDisplay(intent, displayId) != displayId) {
            return ActionResult.Failed(
                "system_intent_requires_main_display",
                "Text sharing would open on the owner's screen instead of this task's display.",
            )
        }
        val obs = observe()
        val window = foreground(obs) ?: return ActionResult.Failed("no_foreground_window")
        val read = current ?: issue(obs).also { current = it }
        val request = ActionRequest(
            actionId = nextActionId("share"),
            toolCallId = key(),
            observationGeneration = read.generation,
            target = ActionTarget(
                ref = "",
                pkg = window.pkg,
                windowId = window.windowId,
                windowType = window.type,
                displayId = displayId,
            ),
            params = ActionParams.System(intent),
            deadline = clock() + ACTION_DEADLINE_MS,
        )
        val result = runCatching { engine.submit(request) }.getOrElse {
            return ActionResult.Failed("gate_error")
        }
        return when (result.action.status) {
            ActionStatus.COMPLETED, ActionStatus.DISPATCHED -> ActionResult.Ok(changed = true)
            ActionStatus.UNKNOWN -> ActionResult.Failed("unknown_outcome")
            ActionStatus.NOT_DISPATCHED -> ActionResult.Failed(result.action.reason ?: "refused")
        }
    }

    /**
     * V-28: alarm/timer/calendar intents go through the same gate every action does.
     *
     * The engine's system-intent path resolves the system handler, pins the package (so OriginOS cannot show its
     * chooser or open a vivo duplicate) and launches on the display the intent belongs to. This port supplies only
     * the mapping from Mika's [com.wangzan101.mika.core.uistate.SystemAction]; a kind with no host intent yet is
     * refused honestly rather than pretended.
     */
    override suspend fun systemAction(
        action: com.wangzan101.mika.core.uistate.SystemAction,
    ): com.wangzan101.mika.core.uistate.SystemActionResult {
        if (readOnlyTask) {
            ReadOnlyTaskPolicy.systemActionRefusal(action)?.let { blocked ->
                record(key(), null, "sys", ActionStatus.NOT_DISPATCHED, blocked.code, current?.id)
                return com.wangzan101.mika.core.uistate.SystemActionResult(
                    ActionResult.Failed(blocked.code, blocked.hint),
                )
            }
        }
        val intent = when (action) {
            is com.wangzan101.mika.core.uistate.SystemAction.SetAlarm ->
                dev.pocketagent.sysintent.SystemIntent.SetAlarm(
                    hour = action.hour,
                    minute = action.minute,
                    label = action.label,
                    days = action.days,
                    vibrate = action.vibrate ?: false,
                    targetDate = action.date,
                )
            is com.wangzan101.mika.core.uistate.SystemAction.SetTimer ->
                dev.pocketagent.sysintent.SystemIntent.SetTimer(action.seconds, action.label)
            is com.wangzan101.mika.core.uistate.SystemAction.AddCalendarEvent ->
                dev.pocketagent.sysintent.SystemIntent.AddEvent(
                    title = action.title,
                    beginMs = action.beginMs,
                    endMs = action.endMs,
                    allDay = action.allDay,
                    location = action.location,
                    description = action.description,
                )
            com.wangzan101.mika.core.uistate.SystemAction.ShowAlarms ->
                dev.pocketagent.sysintent.SystemIntent.ShowAlarms
        }
        if (dev.pocketagent.sysintent.SystemIntents.targetDisplay(intent, displayId) != displayId) {
            return com.wangzan101.mika.core.uistate.SystemActionResult(
                ActionResult.Failed("system_intent_requires_main_display",
                    "This shortcut would open on the owner's screen. Open the calendar app on the task display and use its UI instead."),
            )
        }
        // Refuse before dispatch if the display transport cannot send a requested label.
        if (displayId != dev.pocketagent.contracts.MAIN_DISPLAY_ID) {
            val dropped = runCatching {
                dev.pocketagent.sysintent.IntentCommand.forDisplay(intent, displayId, ownPackage = "dev.pocketagent")
                    ?.droppedText.orEmpty()
            }.getOrDefault(emptyList())
            if (dropped.isNotEmpty()) {
                val code = if (intent is dev.pocketagent.sysintent.SystemIntent.SetTimer) {
                    "timer_label_requires_ui"
                } else {
                    "alarm_label_requires_ui"
                }
                record(key(), null, "sys", ActionStatus.NOT_DISPATCHED, code, current?.id)
                return com.wangzan101.mika.core.uistate.SystemActionResult(
                    result = ActionResult.Failed(code, GateFailureMessages.hintFor(code)),
                    droppedFields = dropped,
                )
            }
        }
        // System intents need a window to route the gate. Submit still captures its own bound observation.
        val light = observeLight()
        val obs = if (foreground(light) != null) light else observe()
        val window = foreground(obs)
            ?: return com.wangzan101.mika.core.uistate.SystemActionResult(
                ActionResult.Failed("no_foreground_window"),
            )
        val read = current ?: issue(obs).also { current = it }
        val alarm = intent as? SystemIntent.SetAlarm
        val alarmReader = readNextAlarm.takeIf { alarm != null }
        val expectedAt = if (alarm?.targetDate != null) {
            runCatching {
                LocalDate.parse(alarm.targetDate).atTime(alarm.hour, alarm.minute)
                    .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            }.getOrNull()
        } else null
        val beforeAlarm = alarmReader?.let { runCatching { it() }.getOrNull() }
        val request = ActionRequest(
            actionId = nextActionId("sys"),
            toolCallId = key(),
            observationGeneration = read.generation,
            target = ActionTarget(
                ref = "",
                pkg = window.pkg,
                windowId = window.windowId,
                windowType = window.type,
                displayId = displayId,
            ),
            params = ActionParams.System(intent),
            deadline = clock() + ACTION_DEADLINE_MS,
        )
        val result = runCatching { engine.submit(request) }.getOrElse {
            return com.wangzan101.mika.core.uistate.SystemActionResult(ActionResult.Failed("gate_error"))
        }
        val status = result.action.status
        val afterAlarm = if (alarmReader != null && status in setOf(ActionStatus.COMPLETED, ActionStatus.DISPATCHED)) {
            awaitAlarmReadback(beforeAlarm, expectedAt, alarmReader)
        } else {
            null
        }
        val postFg = if (status == ActionStatus.COMPLETED) foreground(observeLight())?.pkg else null
        val showingClockUi = alarm != null && postFg != null && postFg != window.pkg
        return com.wangzan101.mika.core.uistate.SystemActionResult(
            result = when (status) {
                ActionStatus.COMPLETED, ActionStatus.DISPATCHED -> ActionResult.Ok(changed = true)
                ActionStatus.UNKNOWN -> ActionResult.Failed("unknown_outcome", GateFailureMessages.hintFor("unknown_outcome"))
                ActionStatus.NOT_DISPATCHED -> {
                    val reason = result.action.reason ?: "refused"
                    ActionResult.Failed(reason, GateFailureMessages.hintFor(reason))
                }
            },
            handledBy = (postFg ?: window.pkg).takeIf { status == ActionStatus.COMPLETED },
            nextAlarmBefore = beforeAlarm,
            nextAlarmAfter = afterAlarm,
            alarmReadable = alarmReader != null,
            showing = showingClockUi,
        )
    }

    /** Clock may save asynchronously after the intent returns. This path only reads AlarmManager. */
    private suspend fun awaitAlarmReadback(before: Long?, expectedAt: Long?, read: () -> Long?): Long? {
        var after: Long? = null
        withTimeoutOrNull(ALARM_READBACK_TIMEOUT_MS) {
            after = runCatching { read() }.getOrNull()
            for (waitMs in ALARM_READBACK_BACKOFF_MS) {
                if (after != null && after != before && (expectedAt == null || after == expectedAt)) break
                waiter.pause(waitMs)
                after = runCatching { read() }.getOrNull()
            }
        }
        return after
    }

    // ---- the one place an input is asked for -------------------------------------------------

    private fun lookup(snapshotId: String?): Issued? {
        if (snapshotId == null) return current
        val read = issued[snapshotId] ?: return null
        // Only the read the model is looking at resolves: an older one describes rows that may have moved.
        return read.takeIf { it === current }
    }

    private fun unknownSnapshot(snapshotId: String?): String =
        if (snapshotId != null && issued.containsKey(snapshotId)) "snapshot_stale" else "snapshot_unknown"

    private suspend fun submit(
        element: Element,
        alias: String?,
        kind: String,
        params: ActionParams,
        read: Issued,
        keySuffix: String = "",
    ): ActionResult = submitWithFlow(element, alias, kind, params, read, keySuffix).second

    private suspend fun submitWithFlow(
        element: Element,
        alias: String?,
        kind: String,
        params: ActionParams,
        read: Issued,
        keySuffix: String = "",
    ): Pair<FlowResult?, ActionResult> = submitTargetWithFlow(
        ActionTarget(
            ref = element.ref,
            pkg = element.pkg,
            windowId = element.windowId,
            windowType = WindowType.APPLICATION,
            role = element.role,
            label = element.label ?: element.value,
            // The run's own display: the engine checks the whole observation is on it, so an action on a virtual
            // display must say so or it would be refused as "wrong display" for a screen that is exactly right.
            displayId = displayId,
        ),
        alias, kind, params, read, keySuffix,
    )

    /**
     * An action that names no element, only the window it acts on — the old loop's `backTarget()`.
     *
     * The window is read fresh, because nothing here depends on an alias: the honest target is whatever app is in
     * front now. No readable window is a refusal rather than a guessed package; a back the gate cannot bind to an app
     * is not one it should dispatch.
     */
    private suspend fun submitGlobal(kind: String, params: ActionParams): ActionResult =
        submitGlobalWithFlow(kind, params, observe()).second

    private suspend fun submitGlobalWithFlow(
        kind: String,
        params: ActionParams,
        obs: Observation,
    ): Pair<FlowResult?, ActionResult> {
        val window = foreground(obs) ?: return null to refused(media.unreadableCode(obs), current?.id)
        val read = current ?: issue(obs).also { current = it }
        return submitTargetWithFlow(
            ActionTarget(
                ref = "",
                pkg = window.pkg,
                windowId = window.windowId,
                windowType = window.type,
                displayId = displayId,
            ),
            null, kind, params, read,
        )
    }

    private suspend fun submitTargetWithFlow(
        target: ActionTarget,
        alias: String?,
        kind: String,
        params: ActionParams,
        read: Issued,
        keySuffix: String = "",
    ): Pair<FlowResult?, ActionResult> {
        val baseKey = callId()?.takeIf { it.isNotBlank() } ?: "a${++actionSeq}"
        val key = if (keySuffix.isEmpty()) baseKey else "$baseKey$keySuffix"
        val request = ActionRequest(
            actionId = nextActionId(key),
            // F5C item 4: the model's call, never the target ref. Two taps on one row are two calls.
            toolCallId = key,
            observationGeneration = read.generation,
            target = target,
            params = params,
            deadline = clock() + ACTION_DEADLINE_MS,
        )
        val checkCommerce = commerceReadOnly && CommerceReadOnlyGuard.applies(request)
        if (checkCommerce && CommerceReadOnlyGuard.blocks(request, read.elements)) {
            return null to refuse(alias, kind, CommerceReadOnlyGuard.CODE, read.id)
        }
        val commerceObservation = if (checkCommerce) observeLight() else null
        if (commerceObservation != null && CommerceReadOnlyGuard.blocks(request, exposed(commerceObservation))) {
            return null to refuse(alias, kind, CommerceReadOnlyGuard.CODE, read.id)
        }
        val probeForSend = if (
            onUnsettledSendAttempt != null &&
            (params is ActionParams.Tap || params is ActionParams.TapAt || params is ActionParams.EditorAction ||
                params is ActionParams.LongPress || params is ActionParams.DoubleTap)
        ) SmsEvidence.withEvidence(commerceObservation ?: observeLight(), defaultSmsPkg = defaultSmsPackage()) else null
        val classifiedAsSend = probeForSend != null &&
            dev.pocketagent.agent.crossapp.SendEvidence.isSendClass(request, probeForSend)
        // Recorded as *dispatched* before the call returns: an input the device has accepted is in flight from the
        // moment it is handed over, and stop has to be able to report that fact even if the commit is still running.
        val at = record(key, alias, kind, ActionStatus.DISPATCHED, null, read.id)
        // The gate may refuse for any of its own reasons; the loop only ever sees a typed result.
        media.invalidateFrameCache()
        val result: FlowResult = runCatching {
            engine.submit(request, retryingTap = kind == "tap_fallback")
        }.getOrElse {
            synchronized(actions) { if (at < actions.size) actions.removeAt(at) }
            if (classifiedAsSend) onUnsettledSendAttempt?.invoke("gate_error")
            return null to refuse(alias, kind, "gate_error", read.id)
        }
        val status = result.action.status
        val code = result.action.reason
        val final = GateAction(key, alias, kind, status, code, clock(), read.id)
        synchronized(actions) { if (at < actions.size && actions[at].toolCallId == key) actions[at] = final else actions += final }
        onAction(final)
        val actionResult = when (status) {
            // A completed injection is not a changed screen. Leaving `changed` null lets ScreenSession settle,
            // diff before/after and classify Done / SmallChange / NoEffect honestly; claiming true here made a tap
            // that did nothing look like `small_change`, so the model never retried (set01 20261129-120337).
            ActionStatus.COMPLETED -> {
                recordAppInteraction(target.pkg)
                ActionResult.Ok(changed = null)
            }
            ActionStatus.DISPATCHED -> ActionResult.Ok(changed = null)
            // The host cannot say what happened: the model must reconcile, never be told it worked.
            ActionStatus.UNKNOWN -> ActionResult.Failed("unknown_outcome", GateFailureMessages.hintFor("unknown_outcome"))
            ActionStatus.NOT_DISPATCHED -> {
                val reason = code ?: "refused"
                ActionResult.Failed(reason, GateFailureMessages.hintFor(reason))
            }
        }
        val approval = result.approval
        val beforeSend = result.sendBaseline?.observation?.let {
            SmsEvidence.withEvidence(it, defaultSmsPkg = defaultSmsPackage())
        }
        if (approval?.isSend == true && beforeSend != null && settleSend != null &&
            status in setOf(ActionStatus.COMPLETED, ActionStatus.DISPATCHED, ActionStatus.UNKNOWN)
        ) {
            waiter.waitStable(1_500L)
            val after = runCatching { readForScreen() }.getOrNull()
            val outcome = settleSend.invoke(approval, beforeSend, after)
            return result to when (outcome) {
                is LoopResult.Done -> if (outcome.receipt == true) ActionResult.Ok(changed = null, settled = true,
                    hint = "The host verified a new outgoing message here. This does not prove the recipient received or read it.")
                    else ActionResult.Failed("send_unknown")
                is LoopResult.HandedBack -> ActionResult.Failed(outcome.detail ?: "send_unknown",
                    "The send is unconfirmed. Do not resend automatically; ask the owner to check it.")
                else -> ActionResult.Failed("send_unknown")
            }
        }
        if (classifiedAsSend || approval?.isSend == true) {
            onUnsettledSendAttempt?.invoke(code ?: if (status == ActionStatus.UNKNOWN) "unknown_outcome" else "send_unconfirmed")
        }
        return result to actionResult
    }

    // ---- aliases ------------------------------------------------------------------------------

    /** The elements a read may expose. A blocked app is not readable: its screen is handed over empty. */
    private fun exposed(obs: Observation): List<Element> = if (obs.blockedApp) emptyList() else obs.elements

    /**
     * Mint `@e1..@eN` for one read, over the rows Mika will actually show.
     *
     * Numbering starts again per read on purpose: `analysis/@e4` and `network/@e4` are different rows, and a table
     * keyed by snapshot is what keeps them apart. A wrapper the table would not print (no name, no action, no scroll)
     * gets no alias, so every alias names something the model can point at.
     */
    private fun issue(obs: Observation): Issued {
        val elements = exposed(obs)
        val id = "s${++minted}"
        val byAlias = LinkedHashMap<String, Element>(elements.size)
        elements.filter(::shown).forEachIndexed { i, e -> byAlias["@e${i + 1}"] = e }
        val winRight = obs.windows.filter { !it.ownedByUs }.mapNotNull { it.bounds?.right }.maxOrNull() ?: 0
        val winBottom = obs.windows.filter { !it.ownedByUs }.mapNotNull { it.bounds?.bottom }.maxOrNull() ?: 0
        val read = Issued(
            id = id,
            generation = obs.generation,
            elements = elements,
            byAlias = byAlias,
            frameWidth = maxOf(elements.maxOfOrNull { it.bounds.right } ?: 0, winRight),
            frameHeight = maxOf(elements.maxOfOrNull { it.bounds.bottom } ?: 0, winBottom),
            ocrInput = obs.ocrInput,
        )
        issued[id] = read
        return read
    }

    /** Whether Mika's element table prints this row — the same predicate as `UiElement.meaningful`. */
    private fun shown(e: Element): Boolean =
        !(e.label.isNullOrBlank() && e.value.isNullOrBlank()) || e.actionable || e.scrollable ||
            e.role == ElementRole.EDIT_TEXT

    /**
     * The host's observation as Mika's snapshot, with [read]'s aliases.
     *
     * The frame advertised is the read's own, never the fresh observation's: the model's coordinates were converted
     * against that frame, so a re-read that saw a slightly different set of rows must not move the grid under them.
     * When an IME `adjustResize` shifts a control vertically or `typeText` updates an `EditText.value` during [peek],
     * preserve its `@eN` alias when the same unique node is still nearby or moves with the editor.
     */
    private fun render(obs: Observation, read: Issued): ScreenSnapshot {
        val elements = exposed(obs)
        val aliasOf = read.byAlias.entries.associate { (a, e) -> identity(e) to a }
        fun resolveAlias(e: Element): String? {
            aliasOf[identity(e)]?.let { return it }
            if (elements.count { sameAliasTarget(e, it) } != 1) return null
            return read.byAlias.entries.singleOrNull { (_, orig) -> sameAliasTarget(orig, e) }
                ?.takeIf { (_, orig) ->
                    val shift = kotlin.math.hypot((centreX(orig) - centreX(e)).toDouble(), (centreY(orig) - centreY(e)).toDouble())
                    shift <= minOf(read.frameWidth, read.frameHeight) * com.wangzan101.mika.core.uistate.RELOCATE_MAX_SHIFT ||
                        canRetainMovedAlias(orig, e, read.elements, elements)
                }?.key
        }
        val window = foreground(obs)
        val isProtectedScreen = media.isProtectedCached(obs)
        val captureErr = if (!isProtectedScreen && obs.windows.isNotEmpty() && elements.isEmpty()) {
            media.lastCaptureRefusal().takeIf { it.isNotBlank() && it != "none" }
        } else {
            null
        }
        return ScreenSnapshot(
            snapshotId = read.id,
            packageName = window?.pkg ?: packageName,
            elements = elements.map { e -> toElement(e, resolveAlias(e) ?: e.ref, read.frameWidth, read.frameHeight) },
            width = read.frameWidth,
            height = read.frameHeight,
            // A blocked app or FLAG_SECURE window is not readable: the loop must not be handed its labels.
            protected = isProtectedScreen,
            hasWindow = obs.windows.isNotEmpty(),
            windows = ObservationWindowTree.build(obs, { e -> resolveAlias(e) }, read.frameWidth, read.frameHeight),
            captureError = captureErr,
        )
    }

    /** The OCR picture now shows [text] in the box, folded the way the send proof folds it. */
    private suspend fun ocrTextLanded(text: String): Boolean {
        val raw = observe()
        val obs = enrich(raw) ?: raw
        if (obs.channel != OcrObservation.CHANNEL || obs.treeProblem == "vd_frame_stale") {
            if (displayId != dev.pocketagent.contracts.MAIN_DISPLAY_ID &&
                (obs.treeProblem == "vd_frame_stale" || media.lastCaptureRefusal() == "vd_frame_stale")
            ) {
                throw MikaHalt(MikaHostEnding.VirtualFrameStale, "vd_frame_stale")
            }
            return false
        }
        val body = ObservationFacts.body(obs, packageName) ?: ""
        val landed = WeChatConversation.fold(body) == WeChatConversation.fold(text)
        DisplayPlanningView.logger("mika-ocr-type display=$displayId landed=$landed characters=${text.length}")
        return landed
    }

    private fun pointInside(e: Element, x: Int, y: Int): Boolean =
        x >= e.bounds.left && x < e.bounds.right && y >= e.bounds.top && y < e.bounds.bottom

    private fun identity(e: Element): String =
        "${e.pkg}\u0000${e.windowId}\u0000${e.ref}\u0000${e.label}\u0000${e.value}\u0000${e.bounds}"

    private fun sameAliasTarget(original: Element, live: Element): Boolean =
        original.pkg == live.pkg && original.windowId == live.windowId && original.displayId == live.displayId && original.ref == live.ref &&
            original.role == live.role && (original.role == ElementRole.EDIT_TEXT || original.label == live.label)

    private fun canRetainMovedAlias(old: Element, live: Element, before: List<Element>, after: List<Element>): Boolean {
        if (old.bounds == live.bounds) return true
        // A large move is valid only when it follows the focused editor's IME layout shift.
        fun sharesRow(e: Element, editor: Element): Boolean =
            e.pkg == editor.pkg && e.windowId == editor.windowId &&
                e.bounds.top < editor.bounds.bottom && editor.bounds.top < e.bounds.bottom
        val editor = after.singleOrNull { it.focused && it.role == ElementRole.EDIT_TEXT && sharesRow(live, it) }
            ?: return false
        val oldEditor = before.singleOrNull { sameAliasTarget(it, editor) && sharesRow(old, it) } ?: return false
        val delta = editor.bounds.top - oldEditor.bounds.top
        return delta != 0 &&
            old.bounds.left == live.bounds.left && old.bounds.right == live.bounds.right &&
            live.bounds.top - old.bounds.top == delta && live.bounds.bottom - old.bounds.bottom == delta
    }

    /**
     * The control a point means: the smallest actionable element containing it.
     *
     * Smallest, not largest: a page-level container contains every point on the screen and tapping it is a tap on
     * nothing. Null when nothing actionable contains the point — the one case that is `point_not_addressable`.
     */
    private data class ResolvedElement(
        val element: Element,
        val read: Issued,
        val relocatedTo: String?,
        val beforeSig: String,
    )

    private sealed interface ElementResolution {
        data class Found(val resolved: ResolvedElement) : ElementResolution
        data class Refused(val result: ActionResult) : ElementResolution
    }

    private fun isToggleLike(e: Element): Boolean =
        e.checkable || e.checked != null || e.selected || e.role == ElementRole.CHECKBOX

    private fun toggleStateChanged(before: Element, afterElements: List<Element>): Boolean {
        val matched = afterElements.firstOrNull {
            it.pkg == before.pkg && it.windowId == before.windowId && it.ref == before.ref
        } ?: afterElements.firstOrNull {
            it.pkg == before.pkg &&
                it.windowId == before.windowId &&
                it.role == before.role &&
                it.bounds == before.bounds
        } ?: return true
        return matched.checked != before.checked ||
            matched.selected != before.selected ||
            matched.stateDescription != before.stateDescription ||
            matched.label != before.label ||
            matched.value != before.value
    }

    private fun sameElementUnchanged(before: Element, after: Element): Boolean =
        before.ref == after.ref &&
            before.pkg == after.pkg &&
            before.windowId == after.windowId &&
            before.bounds == after.bounds &&
            before.focused == after.focused &&
            before.checked == after.checked &&
            before.selected == after.selected &&
            before.enabled == after.enabled &&
            before.label == after.label &&
            before.value == after.value &&
            before.stateDescription == after.stateDescription

    /**
     * Gap #9 + RFIX P2 #9: resolves [ref] in [snapshotId] against the live screen, relocating the element via Mika's
     * [relocate] when it moved/shifted since [snapshot] was taken. Old snapshotIds are still refused as
     * `snapshot_stale`. Returns a sealed [ElementResolution] with no shared mutable failure field.
     */
    private fun resolveElementForAction(ref: String, kind: String, snapshotId: String): ElementResolution {
        val read = lookup(snapshotId)
            ?: return ElementResolution.Refused(refused(unknownSnapshot(snapshotId), snapshotId))
        val named = read.byAlias[ref]
        if (named == null) {
            // B7 §3.2: Messages' real send control is a plain `Text` (desc "Send SMS") whose clickable ancestor is
            // the row. The model names the synthetic `Compose:Draft:Send`, which has no alias and used to end as
            // `effect_unobservable`; resolving it here lets the normal tap path pick the ancestor and the gate
            // submit a send card. A synthetic name with no real control is its own typed refusal.
            val control = sendControlForSyntheticTarget(ref, read)
            if (control != null) {
                return ElementResolution.Found(
                    ResolvedElement(
                        control,
                        read,
                        relocatedTo = null,
                        beforeSig = ObservationFacts.screenSignature(observeLight()),
                    ),
                )
            }
            return ElementResolution.Refused(
                if (isSyntheticSendTarget(ref)) {
                    refuse(ref, kind, "target_not_found", snapshotId)
                } else {
                    refuse(ref, kind, "ref_not_in_observation", snapshotId)
                },
            )
        }
        // An OCR row has no platform node to relocate: its identity is the pixels the model saw, and the action
        // is a coordinate tap at that row's centre, guarded by the observation generation.
        if (named.ref.startsWith(OcrObservation.REF_PREFIX)) {
            return ElementResolution.Found(
                ResolvedElement(named, read, relocatedTo = null, beforeSig = ObservationFacts.screenSignature(observeLight())),
            )
        }
        val live = observeLight()
        val beforeSig = ObservationFacts.screenSignature(live)
        val liveElements = exposed(live)
        val namedId = identity(named)
        val exact = liveElements.singleOrNull { identity(it) == namedId }
        if (exact != null) {
            return ElementResolution.Found(
                ResolvedElement(exact, read.copy(elements = liveElements), relocatedTo = null, beforeSig = beforeSig),
            )
        }
        fun rebound(moved: Element): ElementResolution.Found = ElementResolution.Found(
            ResolvedElement(
                moved,
                read.copy(generation = live.generation.takeIf { it > 0 } ?: read.generation, elements = liveElements),
                relocatedTo = moved.label ?: moved.value.orEmpty(),
                beforeSig = beforeSig,
            ),
        )
        // The alias retained by peek after an IME resize must resolve to the same unique platform node. Pixel
        // requests still use the original frame and hit-test independently.
        if (read.elements.count { sameAliasTarget(named, it) } == 1) {
            liveElements.singleOrNull { sameAliasTarget(named, it) }
                ?.takeIf { canRetainMovedAlias(named, it, read.elements, liveElements) }
                ?.let { return rebound(it) }
        }
        val prevIdx = read.elements.indexOfFirst { it === named }.takeIf { it >= 0 }
            ?: read.elements.indexOfFirst { identity(it) == namedId }
        if (prevIdx < 0) {
            return ElementResolution.Refused(refuse(ref, kind, "ref_expired", snapshotId))
        }
        val beforeLocators = locatorsOf(read.elements)
        val afterLocators = locatorsOf(liveElements)
        val shortSide = minOf(read.frameWidth, read.frameHeight).coerceAtLeast(1)
        return when (val r = relocate(beforeLocators[prevIdx], beforeLocators, afterLocators, shortSide)) {
            is Relocation.Found -> rebound(liveElements[r.index])
            else -> ElementResolution.Refused(refuse(ref, kind, "ref_expired", snapshotId))
        }
    }

    /**
     * B7 §3.2: a name the model gives for "the Send control" that is not an alias in this read.
     *
     * Mika's compose flow names `Compose:Draft:Send` (and reports it back as "Send SMS" / "Send to …"); Messages'
     * tree has no such alias. This recognises those descriptions so a real send control in the same read can be used,
     * and nothing else — a tap on any other non-alias ref keeps the ordinary refusal.
     */
    private fun isSyntheticSendTarget(ref: String): Boolean {
        val value = ref.trim().lowercase()
        if (value == "compose:draft:send") return true
        if (value == "send" || value == "send sms" || value == "发送" || value.startsWith("send to ")) return true // i18n-allow: matched control word, never shown
        return ("send" in value || "发送" in value) && // i18n-allow: matched control word, never shown
            ("draft" in value || "compose" in value || "sms" in value || "element" in value || "target" in value)
    }

    /**
     * The real node a synthetic send target names, or null when this screen has no send control.
     *
     * The measured Messages button is `Text`, desc "Send SMS", with `clickable=false`; the ancestor is the actual
     * target, and [clickableAncestorFor] is what turns this row into it. The id check comes first so a label that
     * merely says "Send" elsewhere cannot win over the real `send_message_button`.
     */
    private fun sendControlForSyntheticTarget(ref: String, read: Issued): Element? {
        if (!isSyntheticSendTarget(ref)) return null
        val visible = read.elements.filter { it.visible && !it.sensitive }
        val byId = visible.filter { element ->
            val id = element.ref.substringAfter(':').lowercase()
            (id.endsWith(":id/send_message_button") || id.contains("send_message_button") ||
                id.contains("send_button")) && isSendWord(element)
        }
        return if (byId.isNotEmpty()) byId.singleOrNull() else visible.singleOrNull(::isSendWord)
    }

    /** The words the SMS send control carries, in the two languages the harness measured. */
    private fun isSendWord(element: Element): Boolean {
        val words = listOfNotNull(element.label, element.value).joinToString(" ").trim().lowercase()
        return words == "send" || words == "send sms" || words == "发送" || words.startsWith("send to ") // i18n-allow: matched control word, never shown
    }

    private fun locatorsOf(elements: List<Element>): List<ElementLocator> {
        var lastNamed: String? = null
        return elements.map { e ->
            val name = e.label ?: e.value.orEmpty()
            val loc = ElementLocator(
                role = roleOf(e),
                name = name,
                resourceId = e.ref.takeUnless { it.startsWith("path:") },
                centerX = centreX(e),
                centerY = centreY(e),
                context = lastNamed,
            )
            if (name.isNotBlank()) lastNamed = name
            loc
        }
    }

    private fun withRelocation(result: ActionResult, relocatedTo: String?): ActionResult =
        if (result is ActionResult.Ok && relocatedTo != null) {
            result.copy(relocated = true, relocatedTo = relocatedTo)
        } else {
            result
        }

    /**
     * Gap #9: resolves a point tap to the smallest actionable element containing ([x], [y]), or — when the point
     * lands inside a non-actionable child — to that child's nearest clickable ancestor (by path prefix or center).
     */
    private fun clickableTargetAt(read: Issued, x: Int, y: Int): Element? {
        controlAt(read, x, y, null)?.let { return it }
        val child = read.elements
            .filter { e ->
                e.visible && !e.actionable &&
                    x >= e.bounds.left && x < e.bounds.right && y >= e.bounds.top && y < e.bounds.bottom
            }
            .minByOrNull { (it.bounds.right - it.bounds.left).toLong() * (it.bounds.bottom - it.bounds.top) }
            ?: return null
        return clickableAncestorFor(read, child)
    }

    /** Finds the nearest clickable ancestor of a non-actionable [child] in [read]. */
    private fun clickableAncestorFor(read: Issued, child: Element): Element? {
        if (child.ref.startsWith("path:")) {
            val parts = child.ref.split(":", limit = 3)
            if (parts.size == 3 && parts[2].isNotEmpty()) {
                val prefix = "path:${parts[1]}:"
                var segs = parts[2]
                while (segs.contains('.')) {
                    segs = segs.substringBeforeLast('.')
                    val candidateRef = prefix + segs
                    read.elements.firstOrNull {
                        it !== child && it.visible && it.actionable &&
                            it.pkg == child.pkg && it.windowId == child.windowId && it.ref == candidateRef
                    }?.let { return it }
                }
            }
        }
        return controlAt(read, centreX(child), centreY(child), child)
    }

    /** Gap #10: locates an on-screen back/up affordance in [obs] via Mika's [BackAffordance.find]. */
    private fun findBackAffordance(obs: Observation): Element? {
        val elements = exposed(obs)
        if (elements.isEmpty()) return null
        val width = elements.maxOfOrNull { it.bounds.right } ?: return null
        val height = elements.maxOfOrNull { it.bounds.bottom } ?: return null
        if (width <= 0 || height <= 0) return null
        val byIndex = elements.mapIndexed { i, e -> i to toBackUiElement(e, i, width, height) }
        val picked = BackAffordance.find(byIndex.map { it.second }, width, height) ?: return null
        val idx = picked.ref.removePrefix("#b").toIntOrNull() ?: return null
        return elements.getOrNull(idx)
    }

    /** Lightweight projection for [BackAffordance.find] only (keeps [toElement] untouched). */
    private fun toBackUiElement(e: Element, index: Int, width: Int, height: Int): UiElement = UiElement(
        ref = "#b$index",
        role = when (e.role) {
            ElementRole.IMAGE -> "Image"
            ElementRole.BUTTON -> "ImageButton"
            else -> roleOf(e)
        },
        name = e.label ?: e.value.orEmpty(),
        centerX = centreX(e),
        centerY = centreY(e),
        bounds = listOf(
            normalize(e.bounds.left, width), normalize(e.bounds.top, height),
            normalize(e.bounds.right, width), normalize(e.bounds.bottom, height),
        ),
        resourceId = e.ref.takeUnless { it.startsWith("path:") },
        clickable = e.actionable,
        editable = e.role == ElementRole.EDIT_TEXT,
        scrollable = e.scrollable,
        focused = e.focused,
        secret = e.sensitiveField,
    )

    private fun controlAt(read: Issued, x: Int, y: Int, exclude: Element?): Element? =
        read.elements
            .filter { e ->
                e !== exclude && e.visible && e.actionable &&
                    x >= e.bounds.left && x < e.bounds.right && y >= e.bounds.top && y < e.bounds.bottom
            }
            .minByOrNull { (it.bounds.right - it.bounds.left).toLong() * (it.bounds.bottom - it.bounds.top) }

    private fun centreX(e: Element): Int = (e.bounds.left + e.bounds.right) / 2

    private fun centreY(e: Element): Int = (e.bounds.top + e.bounds.bottom) / 2

    private fun foreground(obs: Observation): Window? =
        obs.windows.lastOrNull { it.type == WindowType.APPLICATION } ?: obs.windows.lastOrNull()

    private fun refused(code: String, snapshotId: String?): ActionResult {
        record(key(), null, "refused", ActionStatus.NOT_DISPATCHED, code, snapshotId)
        return ActionResult.Failed(code, GateFailureMessages.hintFor(code))
    }

    private fun refuse(ref: String?, kind: String, code: String, snapshotId: String?): ActionResult {
        record(key(), ref, kind, ActionStatus.NOT_DISPATCHED, code, snapshotId)
        return ActionResult.Failed(code, GateFailureMessages.hintFor(code))
    }

    private fun refuseWithHint(
        ref: String?,
        kind: String,
        code: String,
        hint: String?,
        snapshotId: String?,
    ): ActionResult {
        record(key(), ref, kind, ActionStatus.NOT_DISPATCHED, code, snapshotId)
        return ActionResult.Failed(code, hint ?: GateFailureMessages.hintFor(code))
    }

    private fun key(): String = callId()?.takeIf { it.isNotBlank() } ?: "a${++actionSeq}"

    /** Appends one entry and answers its index, so the caller can replace it with the final status. */
    private fun record(
        toolCallId: String,
        ref: String?,
        kind: String,
        status: ActionStatus,
        code: String?,
        snapshotId: String?,
    ): Int {
        val action = GateAction(toolCallId, ref, kind, status, code, clock(), snapshotId)
        synchronized(actions) { actions += action; return actions.size - 1 }
    }

    /**
     * The host's observation as Mika's element table.
     *
     * Centres stay in device pixels (the port's own unit, which `ScreenJson` normalises against the frame); bounds and
     * the frame are in that same pixel space and become the 0–999 grid the model's coordinates use, so a point, a
     * row's centre and the loop's `toPx` all mean the same place.
     */
    /**
     * The host's element as Mika's [UiElement], with every fact the table can print (CAP-2 addendum, G1 gap #3).
     *
     * `resourceId`, `states`, `hint`/`placeholder`, `searchField` and `editable` were dropped here: the model could
     * not see that a switch is on, `ActionEffect` could not see a toggle happen, and `phone_extract`/`phone_dialog`
     * read the (still empty) window tree. `editable` is the host's own answer: after CAP-2 the host role is
     * `EDIT_TEXT` exactly when the node reports `isEditable` (ACTION_SET_TEXT) or is an EditText —
     * `ElementRoles.of`. `ScreenSnapshot.windows` stays empty for now: the observation carries no window tree, so
     * `phone_extract`/`phone_dialog` still answer empty until a later task builds it; the port can only say that
     * much.
     */
    private fun toElement(e: Element, alias: String, width: Int, height: Int): UiElement {
        val baseName = e.label ?: e.value.orEmpty()
        val stateDesc = listOfNotNull(
            e.stateDescription?.trim()?.takeIf { it.isNotEmpty() },
            e.discreteRange?.let { "level ${it.level} of ${it.levels}" },
        ).joinToString(", ").ifEmpty { null }
        val displayName = when {
            stateDesc == null || e.role == ElementRole.EDIT_TEXT -> baseName
            baseName.isBlank() -> stateDesc
            baseName.contains(stateDesc, ignoreCase = true) -> baseName
            else -> "$baseName [$stateDesc]"
        }
        return UiElement(
            ref = alias,
            role = roleOf(e),
            name = displayName,
            centerX = centreX(e),
            centerY = centreY(e),
            bounds = listOf(
                normalize(e.bounds.left, width), normalize(e.bounds.top, height),
                normalize(e.bounds.right, width), normalize(e.bounds.bottom, height),
            ),
            resourceId = readableResourceId(e.ref),
            clickable = e.actionable,
            editable = e.role == ElementRole.EDIT_TEXT,
            scrollable = e.scrollable,
            // The words on an empty field are its placeholder, not content: `hint` marks the row, `placeholder` is the
            // text. Both come from the collector's own `hint` (ElementCollect.kt), never from the label.
            hint = e.role == ElementRole.EDIT_TEXT && e.value.isNullOrEmpty() && !e.hint.isNullOrEmpty(),
            focused = e.focused,
            secret = e.sensitiveField,
            placeholder = e.hint?.takeIf { e.role == ElementRole.EDIT_TEXT },
            searchField = e.searchField,
            states = buildSet {
                if (e.checked == true) add(UiStates.CHECKED)
                else if (e.checkable && e.checked == false) add(UiStates.UNCHECKED)
                if (e.selected) add(UiStates.SELECTED)
                if (!e.enabled) add(UiStates.DISABLED)
            },
        )
    }

    /**
     * Mika's `readableResourceId` (`ScreenReader.kt:310`): the short id after the last `/`, only when it is a word
     * (`^[A-Za-z0-9_]{4,}$` with at least three letters) — `android:id/title` is a word too, but so is every row
     * on Settings; the value is the extract/query contract, not an identity. A positional `path:` ref is never an id.
     */
    private fun readableResourceId(ref: String): String? {
        if (ref.startsWith("path:")) return null
        val short = ref.substringAfterLast('/')
        return short.takeIf {
            Regex("^[A-Za-z0-9_]{4,}$").matches(it) && Regex("[A-Za-z]{3}").containsMatchIn(it)
        }
    }

    /** The host's role names, as the strings Mika's element table prints. */
    private fun roleOf(e: Element): String = when (e.role) {
        ElementRole.TEXT -> "text"
        ElementRole.EDIT_TEXT -> "edittext"
        ElementRole.BUTTON -> "button"
        ElementRole.IMAGE -> "image"
        ElementRole.LIST_ITEM -> "listitem"
        ElementRole.CHECKBOX -> "checkbox"
        ElementRole.OTHER -> "other"
    }

    internal companion object {
        /** One action's own budget; the engine's gate re-checks the stop latch inside it. */
        const val ACTION_DEADLINE_MS = 10_000L

        /** How many reads the port remembers, so a refusal can say "stale" rather than "unknown". */
        const val ISSUED_MEMORY = 8

        /** Event-driven probe window before deciding ACTION_CLICK had no effect (~720 ms ceiling, instant exit on change). */
        const val TAP_FALLBACK_LOOKS = 9
        const val TAP_FALLBACK_LOOK_MS = 80L
        /** Bounded readback polls for toggle/checkable controls after ACTION_CLICK (~240 ms ceiling, never emits TapAt). */
        const val T3_TOGGLE_READBACK_LOOKS = 3
        /** Overlap ratio below which an in-window screen refresh counts as a genuine page/tab switch rather than carousel noise. */
        const val TAP_SAME_PAGE_OVERLAP_THRESHOLD = 0.60
        /** Bounded light polling after tapping a non-EditText search bar until the real editor appears. */
        const val FAKE_INPUT_FOCUS_LOOKS = 5
        const val FAKE_INPUT_FOCUS_POLL_MS = 80L
        /** Hard cap for post-action waitStable so animating pages never stall a step beyond ~650 ms. */
        const val MAX_WAIT_STABLE_MS = 650L
        /** Consecutive launch failures/startup crashes on the same package before halting the run. */
        const val MAX_CONSECUTIVE_LAUNCH_FAILURES = 3
        /** Consecutive off-target snapshots after a launch failure before halting (prevents launcher detour loops). */
        const val MAX_OFF_TARGET_READS_AFTER_LAUNCH_FAILURE = 4
        private const val ALARM_READBACK_TIMEOUT_MS = 3_000L
        // Leave a little of the deadline for the last read and scheduling overhead.
        private val ALARM_READBACK_BACKOFF_MS = listOf(250L, 500L, 1_000L, 1_150L)
    }
}

/**
 * The observation a run is looking at, with the identity a stale check needs.
 *
 * Kept separate from [GateScreenPort] so the loop's model of "what I was looking at" and the gate's do not drift:
 * this is built from the same [Observation] the port hands to the snapshot.
 */
internal data class BoundObservation(
    val displayId: Int,
    val generation: Long,
    val packageName: String?,
    val capturedAtMs: Long,
) {
    /** Whether this binding still describes [obs]: same display, same or newer generation, same app. */
    fun bindsTo(obs: Observation): Boolean =
        obs.displayId == displayId && obs.generation >= generation && obs.windows.firstOrNull()?.pkg == packageName

    companion object {
        fun of(obs: Observation) = BoundObservation(
            displayId = obs.displayId,
            generation = obs.generation,
            packageName = obs.windows.firstOrNull()?.pkg,
            capturedAtMs = obs.capturedAt,
        )
    }
}
