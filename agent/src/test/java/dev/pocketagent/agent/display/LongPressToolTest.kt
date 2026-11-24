package dev.pocketagent.agent.display

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationStamp
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.FlowResult
import dev.pocketagent.engine.TaskState
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TOOLS-1124 §2: long press, as a tool the model can name.
 *
 * `ActionParams.LongPress` already existed for the compatibility self-check, and the device layer already refuses
 * it for a sensitive target (DeviceBackends.kt:359-362). What was missing was the loop's vocabulary: a list row's
 * menu is reached by holding it, and without this the model could only tap and hope.
 *
 * The rule worth pinning is that the hold goes through the *same* gate as everything else — the request carries the
 * real ref, so SensitivityRules judges the element the model named, and a sensitive row is refused there rather than
 * being given a second, unblessed primitive.
 */
class LongPressToolTest {

    private val pkg = "com.android.settings"
    private val row = Element(
        "row-1", ElementRole.LIST_ITEM, "Wi-Fi", pkg = pkg, windowId = 7,
        bounds = Bounds(0, 0, 50, 50), displayId = 4,
    )
    private val observation = Observation(
        taskId = "t", epoch = 1, capturedAt = 1_000, generation = 3, contentVersion = 7, incarnation = "lease-a",
        displayId = 4,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 7, displayId = 4)),
        elements = listOf(row),
    )

    private class Gate : DisplayActionSubmitter {
        val submissions = mutableListOf<dev.pocketagent.contracts.ActionRequest>()
        override fun submit(request: dev.pocketagent.contracts.ActionRequest, plannedAt: ObservationStamp): FlowResult {
            submissions += request
            return FlowResult(TaskState.COMPLETED, ActionResult(ActionStatus.COMPLETED, "long_press"))
        }
    }

    private fun view() = checkNotNull(DisplayPlanningView.from(observation, 4, pkg))

    @Test
    fun aLongPressIsSubmittedAsALongPressOnTheNamedRef() = runBlocking {
        val v = view()
        val ref = checkNotNull(v.nodes.single().ref)
        val gate = Gate()
        val step = DisplayAgentStep(DisplayPlanner { _, _, _ -> DisplayTool.LongPress(ref) }, gate)

        val result = step.run("open the row menu", v, "step-1", 2_000, latestStamp = { v.stamp })

        val submitted = result as DisplayStepResult.Submitted
        val request = gate.submissions.single()
        assertEquals(ActionParams.LongPress, request.params)
        assertEquals(row.ref, request.target.ref)
        assertEquals(pkg, request.target.pkg)
        assertEquals(request, submitted.request)
    }

    @Test
    fun aRefThatWasNotShownIsRefusedRatherThanHeldSomewhereElse() = runBlocking {
        val v = view()
        val gate = Gate()
        val step = DisplayAgentStep(DisplayPlanner { _, _, _ -> DisplayTool.LongPress("invented") }, gate)

        assertEquals(
            DisplayStepResult.InvalidRef,
            step.run("open the row menu", v, "step-1", 2_000, latestStamp = { v.stamp }),
        )
        assertTrue("nothing may be dispatched for a ref the view never had", gate.submissions.isEmpty())
    }

    @Test
    fun theToolIsOfferedWithARefArgumentAndNothingElse() {
        val spec = ModelDisplayPlanner.TOOLS.single { it.name == "long_press" }

        assertTrue("the schema needs a ref: " + spec.parametersJsonSchema, spec.parametersJsonSchema.contains("\"ref\""))
        assertTrue("the description must say it holds: " + spec.description, spec.description.contains("old", ignoreCase = true))
        // It names an element, so it must not also offer coordinates: a hold at a point the model invented is a
        // gesture nothing resolved.
        assertTrue(!spec.parametersJsonSchema.contains("\"x\""))
    }

    @Test
    fun aLongPressOnTheLastTurnIsRefusedLikeAnyOtherAction() = runBlocking {
        // The last turn is for answering. A hold there would start a menu whose result never reaches the owner.
        val v = view()
        val ref = checkNotNull(v.nodes.single().ref)
        val gate = Gate()
        val step = DisplayAgentStep(DisplayPlanner { _, _, _ -> DisplayTool.LongPress(ref) }, gate)

        val result = step.run(
            "open the row menu", v, "step-1", 2_000, latestStamp = { v.stamp },
            context = TurnContext(turn = 11, maxTurns = 12),
        )

        assertEquals(DisplayStepResult.FinalTurnRefused, result)
        assertTrue(gate.submissions.isEmpty())
    }
}
