package dev.pocketagent.agent.display

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationStamp
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.contracts.withoutBlockedApp
import dev.pocketagent.engine.FlowResult
import dev.pocketagent.engine.ObservationFacts
import java.util.UUID

data class PlanningNode(val ref: String?, val role: ElementRole, val label: String?)

class DisplayPlanningView private constructor(
    val stamp: ObservationStamp,
    private val window: Window,
    val nodes: List<PlanningNode>,
    private val targets: Map<String, Element>,
    /**
     * The screen as its picture described it, when the tree could not.
     *
     * Non-null means this view was built from recognised text: there are no element refs to tap, only points, and
     * the model is told so. Empty for a normal tree view.
     */
    val textLines: List<OcrLineView> = emptyList(),
    /** How much of the screen the tree described, when a picture had to be read. */
    val treeQuality: dev.pocketagent.agent.display.ocr.TreeCheck? = null,
) {
    /**
     * A ref that two elements share cannot be resolved to one of them, and one whose element was relabelled is
     * no longer the thing the model chose. Both have no name here: [PlanningNode.ref] is null for them, so the
     * model can read the label but cannot act on it.
     */
    /**
     * The target a target-less action carries.
     *
     * Back names no element, so the fields that would identify one are empty. The display still travels, because
     * the gate refuses a request whose display is not the task's, and the package is the app the run may touch.
     */
    fun backTarget(): ActionTarget = ActionTarget(
        ref = "",
        pkg = window.pkg,
        windowId = window.windowId,
        windowType = window.type,
        displayId = window.displayId,
    )

    fun target(ref: String): ActionTarget? = targets[ref]?.let { element ->
        ActionTarget(
            ref = element.ref,
            pkg = window.pkg,
            windowId = window.windowId,
            windowType = window.type,
            role = element.role,
            label = element.label,
            activity = window.activity,
            displayId = window.displayId,
        )
    }

    companion object {
        /**
         * Why [from] refused, when it did.
         *
         * The distinction is the point: `NO_SCREEN` means there is nothing readable at all (the app is not on
         * this display, another app is in front, the window has no content) and a run that stays here is
         * genuinely blind. `NOTHING_ACTIONABLE` means the page *is* there and drawn, it simply has no node the
         * loop may act on yet (mid-load, a list still empty) — waiting is the right answer, and counting it as
         * "I cannot read the screen" is what reported a page that was visibly on screen as unreadable.
         */
        enum class Refusal { NO_SCREEN, NOTHING_ACTIONABLE }

        /** What the last [from] call refused, on this thread. Read immediately after a null answer. */
        private val lastRefusal = ThreadLocal<Refusal?>()

        fun refusal(): Refusal? = lastRefusal.get()

        /**
         * A view built from the picture's text, for a screen whose tree could not describe it.
         *
         * The nodes list is empty on purpose: there is nothing the model may name by ref here. What it gets is the
         * recognised lines and their points, which the step turns into coordinate taps.
         */
        fun fromText(
            stamp: ObservationStamp,
            packageName: String,
            windowId: Int,
            windowType: WindowType,
            displayId: Int,
            lines: List<OcrLineView>,
            quality: dev.pocketagent.agent.display.ocr.TreeCheck? = null,
        ): DisplayPlanningView = DisplayPlanningView(
            stamp = stamp,
            // A view from text has no window object to point at; the fields a target needs are carried directly,
            // and `ref` is empty because no element was named.
            window = Window(pkg = packageName, type = windowType, windowId = windowId, displayId = displayId),
            nodes = emptyList(),
            targets = emptyMap(),
            textLines = lines,
            treeQuality = quality,
        )

        /** The caller supplies the task's trusted route and an already masked S3 observation. */
        /**
         * Where a refusal is reported.
         *
         * A seam rather than `android.util.Log` directly: this module's planning layer is pure JVM (its tests
         * run without an Android runtime, where `Log.i` throws "not mocked"), and the line still has to reach
         * logcat on a device.
         */
        var logger: (String) -> Unit = {}

        fun from(observation: Observation, displayId: Int, packageName: String): DisplayPlanningView? {
            lastRefusal.remove()
            if (observation.generation < 0 || observation.contentVersion < 0) {
                lastRefusal.set(Refusal.NO_SCREEN)
                return null
            }
            if (!observation.isOnDisplay(displayId)) {
                lastRefusal.set(Refusal.NO_SCREEN)
                return null
            }
            val safe = observation.withoutBlockedApp()
            if (safe.blockedApp) {
                lastRefusal.set(Refusal.NO_SCREEN)
                return null
            }
            // A window that is not the task's app is not a view the loop may act on. This is the check that used
            // to live in the observation backend; keeping it here is what makes "another app is in front" a
            // refusal at the planning layer rather than an empty screen that looks like a broken observation.
            // No window of the task's app in front: the app is not on this display (or something else is).
            val window = ObservationFacts.foregroundWindow(safe) ?: run {
                lastRefusal.set(Refusal.NO_SCREEN)
                return null
            }
            if (window.pkg != packageName || window.windowId <= 0) {
                lastRefusal.set(Refusal.NO_SCREEN)
                return null
            }

            val elements = safe.elements.filter { it.pkg == window.pkg && it.windowId == window.windowId }
            // One line, only when this is about to answer "no view", and it says *which* rule refused. Without
            // it the loop's NO_VIEW is indistinguishable from a backend that read nothing: on the device a page
            // was loaded and readable (`elements=3`) and the run still reported "I cannot read the screen".
            val refused = when {
                elements.isEmpty() -> "no_elements_for_window"
                elements.none { it.visible } -> "all_invisible"
                elements.all { it.sensitiveField || (it.role == ElementRole.EDIT_TEXT && it.sensitive) } ->
                    "all_sensitive"
                else -> "no_nodes"
            }
            val occurrences = elements.groupingBy { it.ref }.eachCount()
            val turn = UUID.randomUUID().toString()
            val targets = mutableMapOf<String, Element>()
            val nodes = elements.asSequence()
                .filter { it.visible && !it.sensitiveField && !(it.role == ElementRole.EDIT_TEXT && it.sensitive) }
                .mapIndexed { index, element ->
                    val ref = "n$index-$turn".takeIf {
                        element.actionable && element.ref.isNotBlank() && occurrences[element.ref] == 1
                    }
                    if (ref != null) targets[ref] = element
                    PlanningNode(ref, element.role, element.label)
                }
                .toList()
            if (nodes.isEmpty()) {
                // A page with visible content but nothing actionable is not a missing screen: it is a list that
                // has not filled in, or a layout still being measured. The loop waits for it rather than
                // reporting the owner's app as unreadable.
                // A window of the task's own app is on this display with nodes in it: the page is there. Whether
                // any of those nodes is *usable* is the other question, and only "no window, or no nodes at all"
                // means the screen cannot be read. (The device's Wi-Fi page reported three nodes before the list
                // filled in — overwhelmingly the NOTHING_ACTIONABLE case, not a missing screen.)
                val kind = Refusal.NOTHING_ACTIONABLE
                lastRefusal.set(kind)
                logger(
                    "planning-view refused=$refused kind=$kind window=${window.pkg}/${window.windowId} " +
                        "elements=${safe.elements.size} inWindow=${elements.size} " +
                        "visible=${elements.count { it.visible }} " +
                        "roles=${elements.groupingBy { it.role }.eachCount()}",
                )
                return null
            }
            return DisplayPlanningView(safe.stamp(), window, nodes, targets)
        }
    }
}

/**
 * The line a verified step shows the owner. Built from the dispatched request, so it names what happened
 * (which role, which label) rather than what the model intended to do.
 */
internal fun DisplayPlanningView.stepLine(tool: DisplayTool): String {
    val node = nodes.firstOrNull { it.ref == (tool as? DisplayTool.NodeAction)?.ref }
    val label = node?.label?.takeIf { it.isNotBlank() } ?: node?.role?.name?.lowercase()
    return when (tool) {
        is DisplayTool.Tap -> "tap:" + (label ?: "node")
        is DisplayTool.Type -> "type:" + (label ?: "field")
        is DisplayTool.Scroll -> "scroll:" + tool.direction.name.lowercase()
        // The view that produced a TapText has no nodes; its lines are the labels.
        is DisplayTool.TapText -> "tapText:#${tool.index}"
        DisplayTool.Wait -> "wait"
        is DisplayTool.Back -> "back"
        is DisplayTool.Done -> "done"
        is DisplayTool.AskUser -> "ask"
    }
}

sealed interface DisplayTool {
    sealed interface NodeAction : DisplayTool {
        val ref: String
        val params: ActionParams
    }

    data class Tap(override val ref: String) : NodeAction {
        override val params = ActionParams.Tap
    }

    data class Type(override val ref: String, val text: String) : NodeAction {
        override val params get() = ActionParams.SetText(text)
    }

    data class Scroll(override val ref: String, val direction: ScrollDirection) : NodeAction {
        override val params get() = ActionParams.Scroll(direction.wire)
    }

    /**
     * Tap a point the model read off the picture.
     *
     * Not a [NodeAction]: it names no element, so it can never claim a semantic click on something the model was
     * not shown. The gate treats it as `TAP_XY` — a coordinate tap — which is exactly what it is.
     */
    data class TapText(val index: Int, val x: Int, val y: Int) : DisplayTool

    data object Wait : DisplayTool

    /** The system back key: the one action that names no node, so it can never reach an unshown element. */
    data object Back : DisplayTool
    data class Done(val answer: String) : DisplayTool
    data class AskUser(val question: String) : DisplayTool
}

enum class ScrollDirection(val wire: String) { FORWARD("forward"), BACKWARD("backward") }

fun interface DisplayPlanner {
    /**
     * @param done what this run has already verified, in order — so the model does not repeat itself. Empty on
     *   the first turn.
     */
    suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool
}

/**
 * A planner that can also work from a picture's text, for a screen with no accessibility tree.
 *
 * Kept separate from [DisplayPlanner] so every existing planner (tests, replays) stays a valid one-argument
 * lambda: a loop whose planner cannot read text simply has no fallback, which is the old behaviour.
 */
fun interface TextScreenPlanner {
    suspend fun nextFromText(
        userText: String,
        lines: List<OcrLineView>,
        quality: dev.pocketagent.agent.display.ocr.TreeCheck?,
        done: List<String>,
    ): DisplayTool
}

/** The production adapter checks the planning stamp at ApprovalEngine ingress and uses submit. */
fun interface DisplayActionSubmitter {
    fun submit(request: ActionRequest, plannedAt: ObservationStamp): FlowResult
}

sealed interface DisplayStepResult {
    data object Refresh : DisplayStepResult
    data object InvalidRef : DisplayStepResult
    data object Wait : DisplayStepResult
    /**
     * The gate ran. [line] is what the owner reads for this step, derived from the *request* that was actually
     * dispatched (never from what the model asked for), so a model cannot relabel a step in the UI.
     */
    data class Submitted(val flow: FlowResult, val line: String) : DisplayStepResult
    data class Done(val answer: String) : DisplayStepResult
    data class AskUser(val question: String) : DisplayStepResult
}

/** S4 single-step skeleton. The caller serializes steps, budgets refreshes and settles after COMPLETED. */
class DisplayAgentStep(
    private val planner: DisplayPlanner,
    private val submitter: DisplayActionSubmitter,
    /**
     * Brackets exactly the gate call.
     *
     * `submit` blocks until the owner answers, and that wait is not the agent spending the run's budget. The
     * bracket lives here rather than around the whole step so a slow *action* still counts against the budget —
     * only the person's thinking time is excluded.
     */
    private val aroundSubmit: (() -> FlowResult) -> FlowResult = { it() },
) {
    suspend fun run(
        userText: String,
        view: DisplayPlanningView,
        actionId: String,
        deadline: Long,
        latestStamp: () -> ObservationStamp?,
        /**
         * What this run has already verified, in order; empty on the first turn. Last so a caller that does not
         * track history can ignore it.
         */
        done: List<String> = emptyList(),
    ): DisplayStepResult {
        if (latestStamp() != view.stamp) return DisplayStepResult.Refresh
        // A view built from a picture has no nodes to name: the planner must be asked in the vocabulary that view
        // supports, or it would answer with refs that cannot resolve.
        val tool = if (view.textLines.isNotEmpty()) {
            // The loop only builds a text view for a planner that declared it can read one (see the loop's own
            // check), so this cast cannot be the first place the pair is found mismatched.
            val textPlanner = planner as? TextScreenPlanner ?: return DisplayStepResult.Wait
            textPlanner.nextFromText(userText, view.textLines, view.treeQuality, done)
        } else {
            planner.next(userText, view.nodes, done)
        }
        if (latestStamp() != view.stamp) return DisplayStepResult.Refresh
        return when (tool) {
            DisplayTool.Wait -> DisplayStepResult.Wait
            // Back needs no ref and therefore needs no view lookup; it still goes through the gate.
            DisplayTool.Back -> {
                val request = ActionRequest(
                    actionId = actionId,
                    toolCallId = actionId,
                    observationGeneration = view.stamp.generation,
                    target = view.backTarget(),
                    params = ActionParams.Back,
                    deadline = deadline,
                )
                DisplayStepResult.Submitted(aroundSubmit { submitter.submit(request, view.stamp) }, "back")
            }
            is DisplayTool.TapText -> {
                // The model tapped words it read off the picture. The point comes from the line it named, never
                // from its own numbers: a coordinate it invented could land anywhere on the screen.
                val line = view.textLines.getOrNull(tool.index) ?: return DisplayStepResult.InvalidRef
                val request = ActionRequest(
                    actionId = actionId,
                    toolCallId = actionId,
                    observationGeneration = view.stamp.generation,
                    target = view.backTarget(),
                    params = ActionParams.TapAt(line.x, line.y),
                    deadline = deadline,
                )
                DisplayStepResult.Submitted(aroundSubmit { submitter.submit(request, view.stamp) }, "tapText:" + line.text)
            }
            is DisplayTool.Done -> DisplayStepResult.Done(tool.answer)
            is DisplayTool.AskUser -> DisplayStepResult.AskUser(tool.question)
            is DisplayTool.NodeAction -> {
                val target = view.target(tool.ref) ?: return DisplayStepResult.InvalidRef
                val request = ActionRequest(
                    actionId = actionId,
                    toolCallId = actionId,
                    observationGeneration = view.stamp.generation,
                    target = target,
                    params = tool.params,
                    deadline = deadline,
                )
                DisplayStepResult.Submitted(aroundSubmit { submitter.submit(request, view.stamp) }, view.stepLine(tool))
            }
        }
    }
}
