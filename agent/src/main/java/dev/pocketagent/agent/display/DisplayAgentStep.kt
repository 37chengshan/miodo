package dev.pocketagent.agent.display

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationStamp
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.withoutBlockedApp
import dev.pocketagent.engine.FlowResult
import dev.pocketagent.engine.ObservationFacts
import java.util.UUID

internal data class PlanningNode(val ref: String?, val role: ElementRole, val label: String?)

internal class DisplayPlanningView private constructor(
    val stamp: ObservationStamp,
    private val window: Window,
    val nodes: List<PlanningNode>,
    private val targets: Map<String, Element>,
) {
    /**
     * A ref that two elements share cannot be resolved to one of them, and one whose element was relabelled is
     * no longer the thing the model chose. Both have no name here: [PlanningNode.ref] is null for them, so the
     * model can read the label but cannot act on it.
     */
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
        /** The caller supplies the task's trusted route and an already masked S3 observation. */
        fun from(observation: Observation, displayId: Int, packageName: String): DisplayPlanningView? {
            if (observation.generation < 0 || observation.contentVersion < 0 || !observation.isOnDisplay(displayId)) {
                return null
            }
            val safe = observation.withoutBlockedApp()
            if (safe.blockedApp) return null
            val window = ObservationFacts.foregroundWindow(safe) ?: return null
            if (window.pkg != packageName || window.windowId <= 0) return null

            val elements = safe.elements.filter { it.pkg == window.pkg && it.windowId == window.windowId }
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
            if (nodes.isEmpty()) return null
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
        DisplayTool.Wait -> "wait"
        is DisplayTool.Done -> "done"
        is DisplayTool.AskUser -> "ask"
    }
}

internal sealed interface DisplayTool {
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

    data object Wait : DisplayTool
    data class Done(val answer: String) : DisplayTool
    data class AskUser(val question: String) : DisplayTool
}

internal enum class ScrollDirection(val wire: String) { FORWARD("forward"), BACKWARD("backward") }

internal fun interface DisplayPlanner {
    suspend fun next(userText: String, nodes: List<PlanningNode>): DisplayTool
}

/** The production adapter checks the planning stamp at ApprovalEngine ingress and uses submit. */
internal fun interface DisplayActionSubmitter {
    fun submit(request: ActionRequest, plannedAt: ObservationStamp): FlowResult
}

internal sealed interface DisplayStepResult {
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
internal class DisplayAgentStep(
    private val planner: DisplayPlanner,
    private val submitter: DisplayActionSubmitter,
) {
    suspend fun run(
        userText: String,
        view: DisplayPlanningView,
        actionId: String,
        deadline: Long,
        latestStamp: () -> ObservationStamp?,
    ): DisplayStepResult {
        if (latestStamp() != view.stamp) return DisplayStepResult.Refresh
        val tool = planner.next(userText, view.nodes)
        if (latestStamp() != view.stamp) return DisplayStepResult.Refresh
        return when (tool) {
            DisplayTool.Wait -> DisplayStepResult.Wait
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
                DisplayStepResult.Submitted(submitter.submit(request, view.stamp), view.stepLine(tool))
            }
        }
    }
}
