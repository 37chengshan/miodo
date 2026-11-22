package dev.pocketagent.agent.display

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationStamp
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.FlowResult
import dev.pocketagent.engine.TaskState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class DisplayAgentStepTest {
    private val pkg = "com.android.settings"
    private val target = Element(
        "settings:id/internet", ElementRole.BUTTON, "Internet", pkg = pkg, windowId = 7,
        bounds = Bounds(0, 0, 50, 50), displayId = 4,
    )
    private val observation = Observation(
        taskId = "settings-task", epoch = 1, capturedAt = 1_000, generation = 3,
        contentVersion = 7, incarnation = "lease-a", displayId = 4,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 7, displayId = 4)),
        elements = listOf(target),
    )

    @Test
    fun submitsOneRequestBoundToTheObservedNodeAndPropagatesGateUnknown() = runBlocking {
        val view = view()
        val gate = FakeSubmitter()
        val step = DisplayAgentStep(DisplayPlanner { _, nodes, _ -> DisplayTool.Tap(checkNotNull(nodes.single().ref)) }, gate)

        val result = step.run("Check Wi-Fi", view, "step-1", 2_000, latestStamp = { view.stamp })

        // The step line comes from the dispatched request, not from the model's wording. M08b: the request travels
        // with the result too, so the loop can tell a send from any other completed action.
        val submitted = result as DisplayStepResult.Submitted
        assertEquals(gate.result, submitted.flow)
        assertEquals("tap:Internet", submitted.line)
        val (request, stamp) = gate.submissions.single()
        assertEquals("the dispatched request is carried back", request, submitted.request)
        assertEquals(view.stamp, stamp)
        assertEquals(observation.generation, request.observationGeneration)
        assertEquals(target.displayId, request.target.displayId)
        assertEquals(target.windowId, request.target.windowId)
        assertEquals(target.ref, request.target.ref)
        assertEquals(ActionParams.Tap, request.params)
    }

    @Test
    fun invalidationWhileTheModelThinksDoesNotCallTheGate() = runBlocking {
        val view = view()
        var latest = view.stamp
        val gate = FakeSubmitter()
        val step = DisplayAgentStep(DisplayPlanner { _, nodes, _ ->
            latest = latest.copy(contentVersion = latest.contentVersion + 1)
            DisplayTool.Tap(checkNotNull(nodes.single().ref))
        }, gate)

        assertEquals(DisplayStepResult.Refresh, step.run("Check Wi-Fi", view, "step-1", 2_000, latestStamp = { latest }))
        assertEquals(0, gate.submissions.size)
    }

    @Test
    fun anOldRefCannotBeReusedAfterRefreshEvenWithIdenticalNodes() = runBlocking {
        val oldRef = checkNotNull(view().nodes.single().ref)
        val refreshed = view(observation.copy(generation = 4))
        val gate = FakeSubmitter()
        val step = DisplayAgentStep(DisplayPlanner { _, _, _ -> DisplayTool.Tap(oldRef) }, gate)

        assertEquals(
            DisplayStepResult.InvalidRef,
            step.run("Check Wi-Fi", refreshed, "step-2", 2_000, latestStamp = { refreshed.stamp }),
        )
        assertEquals(0, gate.submissions.size)
    }

    @Test
    fun foreignWindowsAndBlockedAppsHaveNoModelView() {
        val foreign = observation.copy(windows = observation.windows.map { it.copy(displayId = 0) })
        assertNull(DisplayPlanningView.from(foreign, 4, pkg))

        val blocked = observation.copy(
            windows = observation.windows + Window("com.icbc", WindowType.APPLICATION, windowId = 8, displayId = 4),
        )
        assertNull(DisplayPlanningView.from(blocked, 4, pkg))
    }

    @Test
    fun credentialFieldsAreAbsentAndDuplicateRefsAreNotActionable() {
        val password = target.copy(ref = "password", label = "secret", sensitiveField = true)
        val view = view(observation.copy(elements = listOf(target, target.copy(visible = false), password)))

        assertFalse(view.nodes.any { it.label == "secret" })
        assertNull(view.nodes.single().ref)
    }

    private fun view(snapshot: Observation = observation): DisplayPlanningView =
        checkNotNull(DisplayPlanningView.from(snapshot, 4, pkg))

    private class FakeSubmitter : DisplayActionSubmitter {
        val submissions = mutableListOf<Pair<ActionRequest, ObservationStamp>>()
        val result = FlowResult(TaskState.NEEDS_OWNER, ActionResult(ActionStatus.UNKNOWN, "ack_missing"))

        override fun submit(request: ActionRequest, plannedAt: ObservationStamp): FlowResult {
            submissions += request to plannedAt
            return result
        }
    }
}
