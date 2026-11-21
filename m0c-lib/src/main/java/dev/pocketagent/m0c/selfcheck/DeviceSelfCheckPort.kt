/*
 * W5e: the compatibility self-check, wired to this device layer.
 *
 * The runner, its ordering, its dependency skips and its timeouts are `m0c-core/.../selfcheck/` (ported from
 * wangzan101/Mika, Apache-2.0 — see NOTICE). This file is the port implementation that was missing: the one the
 * report called for, using the display, input and observation layers this app already has.
 *
 * Two invariants shape everything here, and they are not negotiable:
 *
 *  1. **Every action goes through `ApprovalEngine.submit`.** The port never injects a touch or a key directly. That
 *     is what makes the self-check evidence about the *real* path (gate, hit test, occlusion, display binding)
 *     rather than about a second, untested one — and it is why a self-check cannot pass on a build whose gate would
 *     refuse the same step in a task.
 *  2. **`release()` runs on every way out.** The runner calls it in a `finally`; this class makes it idempotent and
 *     also reachable by the caller, because a display left behind is worse than a check that did not run.
 *
 * The target is **this APK's own inbox** (`InboxActivity`), launched onto the virtual display through the lease
 * shell. No second APK is installed and nothing on the owner's screen is opened.
 */
package dev.pocketagent.m0c.selfcheck

import android.util.Log
import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.kind
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.engine.ApprovalEngine
import dev.pocketagent.engine.FlowResult
import dev.pocketagent.engine.ObservationFacts
import dev.pocketagent.engine.TaskState
import dev.pocketagent.m0c.M0cService
import dev.pocketagent.m0c.display.DisplayMode
import dev.pocketagent.m0c.display.TaskDisplay
import dev.pocketagent.m0c.display.TaskDisplayStart
import dev.pocketagent.selfcheck.SelfCheckElements
import dev.pocketagent.selfcheck.SelfCheckPort
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [SelfCheckPort] over one real virtual display.
 *
 * One instance is one run: the display and the engine are created by [ensureDisplay] and destroyed by [release].
 * Creating either in the constructor would make a check that never started still cost a display.
 *
 * [launchTarget] is a seam rather than a direct call because the launch is the one step whose *destination* is the
 * whole point: a test proves that the target went onto the display and not onto the owner's screen, and that
 * decision is `M0cService.launchOnTaskDisplay`'s, which needs a shell no unit test has.
 */
class DeviceSelfCheckPort(
    private val service: M0cService,
    /** Opens the bundled inbox onto the task display. False when it could not be opened there at all. */
    private val launchTarget: () -> Boolean = {
        service.launchOnTaskDisplay(service.packageName, M0cService.INBOX_ACTIVITY)
    },
    /** The owner's own screen's top activity, for the never-touched check. */
    private val ownerTop: () -> String? = { service.ownerScreenTop() },
    /** Whether text recognition exists in this build; null means the check is skipped, not failed. */
    private val ocr: (() -> String?)? = null,
    private val log: (String) -> Unit = { Log.i(TAG, it) },
) : SelfCheckPort {

    private val released = AtomicBoolean(false)
    private var display: TaskDisplay? = null
    private var start: TaskDisplayStart.OnVirtual? = null
    private var engine: ApprovalEngine? = null
    private var displayId: Int = dev.pocketagent.contracts.MAIN_DISPLAY_ID
    private var actionId = 0

    /**
     * Creates the display. Idempotent: the runner calls this once, and a second call must not leave two displays.
     *
     * The display is asked for as [DisplayMode.VirtualOnly]: a self-check that fell back to the owner's screen would
     * tap on their phone, and "did the owner's screen stay put" would then be a check that failed because of the
     * check itself.
     */
    override fun ensureDisplay() {
        if (display != null) return
        val taskDisplay = service.taskDisplay(DisplayMode.VirtualOnly)
        display = taskDisplay
        val started = runBlockingStart(taskDisplay)
        val onVirtual = started as? TaskDisplayStart.OnVirtual
            ?: throw IllegalStateException("no virtual display: ${started.refusalName()}")
        start = onVirtual
        displayId = onVirtual.lease.displayId
        log("selfcheck display=$displayId")
        // The engine is created here rather than in openTarget: every action below needs it, and building it after
        // the first observation would mean the actions went through a different gate than the one that read them.
        engine = service.newEngine(SELF_CHECK_TASK, waitForTarget = false, displayId = displayId)
    }

    /**
     * Opens the bundled inbox on the display and waits for its window.
     *
     * The wait is the whole method: `am start` returning true only means the shell accepted the command, and the
     * tree read immediately afterwards is often the launcher's. A failure here is a real failure of this item, so
     * it throws with what it saw rather than returning quietly.
     */
    override fun openTarget() {
        val current = engine ?: throw IllegalStateException("the display does not exist")
        if (!launchTarget()) throw IllegalStateException("the target could not be opened on the display")
        val deadline = System.currentTimeMillis() + OPEN_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val tree = runCatching { observe(current) }.getOrNull()
            val window = tree?.let { ObservationFacts.foregroundWindow(it) }
            if (window != null && window.pkg == service.packageName && window.displayId == displayId) return
            Thread.sleep(POLL_MS)
        }
        throw IllegalStateException("the target did not reach the display within ${OPEN_TIMEOUT_MS} ms")
    }

    /**
     * The tree as the model would read it: one `role: label` line per visible element.
     *
     * The same shape `DisplayPlanningView` shows, so a label the check looks for is a label a task could have seen.
     * Elements on another display are excluded: the whole point of the check is *this* screen.
     */
    override fun readTree(): List<String> {
        val observation = observe(requireEngine())
        return observation.elements
            .filter { it.visible && it.displayId == displayId }
            .map { element -> "${element.role.name.lowercase()}: ${element.label.orEmpty()}" }
    }

    override fun tap(label: String) = act(label, ActionParams.Tap)

    override fun longPress(label: String) = act(label, ActionParams.LongPress)

    override fun typeIntoTarget(text: String) {
        val element = requireElement(label = SelfCheckInputLabel)
        submit(ActionRequest(
            actionId = nextActionId(),
            toolCallId = "selfcheck-type",
            observationGeneration = requireEngine().observeForLoop().generation,
            target = targetFor(element),
            params = ActionParams.SetText(text),
            deadline = System.currentTimeMillis() + ACTION_TIMEOUT_MS,
        ))
    }

    /**
     * The field's text, from a fresh observation.
     *
     * Deliberately not read from the node the action resolved: that node belongs to an observation the action may
     * have replaced, and a stale node's text is exactly the "looks typed but was not" case this check exists for.
     */
    override fun readBackField(label: String): String? =
        observe(requireEngine()).elements
            .filter { it.displayId == displayId && it.visible && it.role == ElementRole.EDIT_TEXT }
            .firstOrNull { element -> SelfCheckElements.matches(element, label) }
            ?.value

    /**
     * Whether the named field holds input focus.
     *
     * The platform reports focus on the *node*, and this app's observation carries it as the element being the
     * focused window's editable field with a non-null value or the window being marked focused. The conservative
     * answer is what the check needs: "did my tap land on the field" is answered by the field being the editable
     * field of the focused window on this display.
     */
    override fun hasFocus(label: String): Boolean {
        val observation = observe(requireEngine())
        val window = ObservationFacts.foregroundWindow(observation) ?: return false
        if (window.displayId != displayId) return false
        return observation.elements.any { element ->
            element.displayId == displayId &&
                element.windowId == window.windowId &&
                element.role == ElementRole.EDIT_TEXT &&
                element.visible &&
                SelfCheckElements.matches(element, label)
        }
    }

    override fun scroll() {
        val element = requireElement(label = null)
        submit(ActionRequest(
            actionId = nextActionId(),
            toolCallId = "selfcheck-scroll",
            observationGeneration = requireEngine().observeForLoop().generation,
            target = targetFor(element),
            params = ActionParams.Scroll("forward"),
            deadline = System.currentTimeMillis() + ACTION_TIMEOUT_MS,
        ))
    }

    /**
     * The system back key, aimed at **this** display.
     *
     * `ActionParams.Back` carries no target, and the gate resolves the display from the target it was given — so the
     * target is filled in with this display's id. Without it the key would go to the owner's screen, which is the
     * one thing a self-check may never do.
     */
    override fun back() {
        val window = ObservationFacts.foregroundWindow(observe(requireEngine()))
            ?: throw IllegalStateException("nothing is on the display to go back from")
        submit(ActionRequest(
            actionId = nextActionId(),
            toolCallId = "selfcheck-back",
            observationGeneration = requireEngine().observeForLoop().generation,
            target = dev.pocketagent.contracts.ActionTarget(
                ref = "",
                pkg = window.pkg,
                windowId = window.windowId,
                windowType = window.type,
                displayId = displayId,
            ),
            params = ActionParams.Back,
            deadline = System.currentTimeMillis() + ACTION_TIMEOUT_MS,
        ))
    }

    /** Null when this build has no text recognition; the runner turns that into `skipped`, not `failed`. */
    override fun screenshotText(): String? = ocr?.invoke()

    override fun mainScreenTop(): String? = runCatching { ownerTop() }.getOrNull()

    /**
     * Ends the display, once.
     *
     * Idempotent because two paths can reach it — the runner's `finally` and a caller tearing down after a
     * cancellation — and releasing twice would try to close a lease that is already gone.
     */
    override fun release() {
        if (!released.compareAndSet(false, true)) return
        engine?.let { runCatching { service.endEngineFor(SELF_CHECK_TASK) } }
        engine = null
        val started = start
        start = null
        display = null
        if (started != null) {
            runCatching { runBlockingRelease(started) }
                .onFailure { log("selfcheck release failed: ${it.javaClass.simpleName}") }
        }
    }

    // --- the gate ---------------------------------------------------------------------------------------

    /** One tap or hold, through the gate, with the element resolved from a fresh observation. */
    private fun act(label: String, params: ActionParams) {
        val element = requireElement(label)
        submit(ActionRequest(
            actionId = nextActionId(),
            toolCallId = "selfcheck-${params.kindOf()}",
            observationGeneration = requireEngine().observeForLoop().generation,
            target = targetFor(element),
            params = params,
            deadline = System.currentTimeMillis() + ACTION_TIMEOUT_MS,
        ))
    }

    /**
     * Submits and insists on an outcome.
     *
     * Every non-completed state is a failure of the check, with the engine's own reason: `NEEDS_OWNER` means the
     * gate wanted the owner (a self-check must never raise an approval card), `HANDOFF` means the observation was
     * refused, and `UNKNOWN` means "maybe performed", which this check must not paper over.
     */
    private fun submit(request: ActionRequest): FlowResult {
        val result = requireEngine().submit(request)
        if (result.state != TaskState.COMPLETED) {
            throw IllegalStateException(
                "${request.params.kindOf()} was not carried out: ${result.state.name.lowercase()} " +
                    "(${result.action.reason.orEmpty()})",
            )
        }
        return result
    }

    private fun observe(engine: ApprovalEngine): Observation = engine.observeForLoop()

    /**
     * The element [label] names, from a fresh observation on this display.
     *
     * A blank label means "the editable field": that is what the type checks act on, and it is what the target has
     * exactly one of. Anything else matches a label or a hint, case-insensitively — the hint is what an empty
     * `EditText` shows, and it is the only name the input has before anything is typed.
     */
    /**
     * The element [label] names, found by [SelfCheckElements.find] — the rule itself lives in `m0c-core`, where it can
     * be tested without a service, and this is only the observation and the error message.
     */
    private fun requireElement(label: String?): Element {
        val observation = observe(requireEngine())
        val onDisplay = observation.elements.filter { it.displayId == displayId && it.visible }
        return SelfCheckElements.find(observation.elements, label, displayId) ?: throw IllegalStateException(
            "nothing on the display is called ${label ?: "a text field"} " +
                "(saw ${onDisplay.count { it.actionable }} actionable elements)",
        )
    }

    private fun targetFor(element: Element) = dev.pocketagent.contracts.ActionTarget(
        ref = element.ref,
        pkg = element.pkg,
        windowId = element.windowId,
        windowType = dev.pocketagent.contracts.WindowType.APPLICATION,
        role = element.role,
        label = element.label,
        displayId = displayId,
    )

    private fun requireEngine(): ApprovalEngine =
        engine ?: throw IllegalStateException("the display does not exist")

    private fun nextActionId(): String = "selfcheck-${++actionId}"

    // --- display helpers --------------------------------------------------------------------------------

    /**
     * `TaskDisplay.start()` suspends, and this port is a blocking interface on purpose (see the runner's header):
     * the port is called from the runner's own worker thread, so blocking here is correct and there is no
     * coroutine scope to borrow.
     */
    private fun runBlockingStart(taskDisplay: TaskDisplay): TaskDisplayStart =
        kotlinx.coroutines.runBlocking { taskDisplay.start() }

    private fun runBlockingRelease(started: TaskDisplayStart.OnVirtual) =
        kotlinx.coroutines.runBlocking { started.release() }

    private fun TaskDisplayStart.refusalName(): String = when (this) {
        is TaskDisplayStart.OnVirtual -> "on virtual"
        is TaskDisplayStart.FellBackToMain -> "fell back to the main screen: ${reason.name.lowercase()}"
        is TaskDisplayStart.HandedBack -> "handed back: ${reason.name.lowercase()}"
        TaskDisplayStart.OnMain -> "the main screen"
    }

    private fun ActionParams.kindOf(): String = this.kind.name.lowercase()

    private companion object {
        const val TAG = "PA-SELFCHECK"
        const val SELF_CHECK_TASK = "selfcheck"
        const val OPEN_TIMEOUT_MS = 15_000L
        const val POLL_MS = 250L
        const val ACTION_TIMEOUT_MS = 15_000L
    }
}

/**
 * The label the type checks act on: the same string the runner requires in the tree, so a target whose field is
 * labelled differently fails `read tree` with a name rather than failing `type` with "nothing found".
 */
private const val SelfCheckInputLabel = "输入消息"
