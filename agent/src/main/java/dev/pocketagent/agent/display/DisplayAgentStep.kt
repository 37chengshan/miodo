package dev.pocketagent.agent.display

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.withoutBlockedApp
import dev.pocketagent.engine.FlowResult
import dev.pocketagent.engine.ObservationFacts
import java.util.UUID

internal data class DisplayObservationStamp(
    val taskId: String,
    val epoch: Long,
    val displayId: Int,
    val incarnation: String,
    val generation: Long,
    val contentVersion: Long,
) {
    companion object {
        fun from(observation: Observation) = with(observation) {
            DisplayObservationStamp(taskId, epoch, displayId, incarnation, generation, contentVersion)
        }
    }
}

internal data class PlanningNode(val ref: String?, val role: ElementRole, val label: String?)

internal class DisplayPlanningView private constructor(
    val stamp: DisplayObservationStamp,
    private val window: Window,
    val nodes: List<PlanningNode>,
    private val targets: Map<String, Element>,
) {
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
            return DisplayPlanningView(DisplayObservationStamp.from(safe), window, nodes, targets)
        }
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

/** The production adapter must verify [plannedAt] at ApprovalEngine ingress and use submit. */
internal fun interface DisplayActionSubmitter {
    fun submit(request: ActionRequest, plannedAt: DisplayObservationStamp): FlowResult
}

internal sealed interface DisplayStepResult {
    data object Refresh : DisplayStepResult
    data object InvalidRef : DisplayStepResult
    data object Wait : DisplayStepResult
    data class Submitted(val flow: FlowResult) : DisplayStepResult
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
        latestStamp: () -> DisplayObservationStamp?,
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
                DisplayStepResult.Submitted(submitter.submit(request, view.stamp))
            }
        }
    }
}
