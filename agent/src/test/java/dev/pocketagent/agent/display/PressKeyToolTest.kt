package dev.pocketagent.agent.display

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.KeySpec
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationStamp
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.FlowResult
import dev.pocketagent.engine.TaskState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TOOLS-1124 §2: pressing a key, but only the keys a screen needs.
 *
 * Mika's `press_key` whitelists navigation and editing keys and refuses Home, recents, volume, power and the
 * assistant key, with a stated reason: those act on the *phone*, not on the screen being worked
 * (uistate/PressKeys.kt:7-30, Apache-2.0, 6408516c). This takes that list and drops the ones this app should not
 * press even on a screen — see [KeySpec].
 *
 * A key is its own action kind rather than a tap: it names no element and touches no pixel, which is exactly why the
 * gate must be able to judge it without inventing a target.
 */
class PressKeyToolTest {

    private val pkg = "com.android.settings"
    private val field = Element(
        "search-1", ElementRole.EDIT_TEXT, "Search settings", pkg = pkg, windowId = 7,
        bounds = Bounds(0, 0, 50, 50), displayId = 4,
    )
    private val observation = Observation(
        taskId = "t", epoch = 1, capturedAt = 1_000, generation = 3, contentVersion = 7, incarnation = "lease-a",
        displayId = 4,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 7, displayId = 4)),
        elements = listOf(field),
    )

    private class Gate : DisplayActionSubmitter {
        val submissions = mutableListOf<dev.pocketagent.contracts.ActionRequest>()
        override fun submit(request: dev.pocketagent.contracts.ActionRequest, plannedAt: ObservationStamp): FlowResult {
            submissions += request
            return FlowResult(TaskState.COMPLETED, ActionResult(ActionStatus.COMPLETED, "key"))
        }
    }

    private fun view() = checkNotNull(DisplayPlanningView.from(observation, 4, pkg))

    @Test
    fun enterIsDeliveredAsAnEditorActionOnTheField() = runBlocking {
        // c12 5a changed this: a bare ENTER is refused by the gate (`key_submit_needs_field` — a key names no element
        // to bind), so the step turns the two submit keys into the action the engine already models for "run this
        // field": an EditorAction on the field the run typed into. The gate and the send guard are unchanged; only the
        // params and the target differ.
        val v = view()
        val gate = Gate()
        val step = DisplayAgentStep(DisplayPlanner { _, _, _ -> DisplayTool.PressKey(KeySpec.ENTER) }, gate)

        val result = step.run("run the search", v, "step-1", 2_000, latestStamp = { v.stamp })

        val request = gate.submissions.single()
        assertTrue(
            "a submit key is an editor action, not a bare key: ${request.params}",
            request.params is ActionParams.EditorAction,
        )
        assertEquals("enter", (request.params as ActionParams.EditorAction).action)
        // And it is bound to the field, which is what the gate needs to bind its approval.
        assertEquals(field.ref, request.target.ref)
        assertTrue(result is DisplayStepResult.Submitted)
    }

    @Test
    fun onlyTheAllowedKeysCanBeTyped() {
        // The whitelist is a closed enum, so there is no "key = 26" hole: a model cannot press power, volume, home or
        // the assistant key, and it cannot press a key that does not exist here.
        val allowed = KeySpec.entries.map { it.wire }
        assertEquals(listOf("enter", "search", "back", "tab", "escape", "delete"), allowed)
    }

    @Test
    fun anUnknownKeyNameIsRefusedRatherThanTheNearestKey() = runBlocking {
        val planner = plannerSaying("""{"key":"home"}""")
        // Home would leave the app the task is working in; "the nearest allowed key" would be back, which is a
        // different instruction entirely.
        assertEquals(DisplayTool.Malformed("press_key"), planner.next("press home", emptyList(), emptyList()))
    }

    @Test
    fun backStaysAvailableAsItsOwnToolAndAsAKey() {
        // `back` predates this tool and is untouched; the key form exists because a search field's IME sometimes
        // consumes KEYCODE_BACK differently from GLOBAL_ACTION_BACK, and a model should not have to guess which.
        val names = ModelDisplayPlanner.TOOLS.map { it.name }
        assertTrue(names.contains("back"))
        assertTrue(names.contains("press_key"))
    }

    @Test
    fun aKeyOnTheLastTurnIsRefused() = runBlocking {
        val v = view()
        val gate = Gate()
        val step = DisplayAgentStep(DisplayPlanner { _, _, _ -> DisplayTool.PressKey(KeySpec.ENTER) }, gate)

        val result = step.run(
            "run the search", v, "step-1", 2_000, latestStamp = { v.stamp },
            context = TurnContext(turn = 11, maxTurns = 12),
        )

        assertEquals(DisplayStepResult.FinalTurnRefused, result)
        assertTrue(gate.submissions.isEmpty())
    }

    @Test
    fun enterOnASubmitControlIsStillJudgedByTheGate() {
        // A key names no element, so the gate cannot classify a label. That is why ENTER is in the sensitive set:
        // pressing it in a chat box sends the message, and the approval rules must treat it as the submit it is.
        assertTrue("ENTER can submit: ${KeySpec.ENTER}", KeySpec.ENTER.submits)
    }

    private fun plannerSaying(arguments: String): ModelDisplayPlanner {
        val turn = dev.pocketagent.llm.Turn(
            null, null, listOf(dev.pocketagent.llm.ToolCall("c1", "press_key", arguments)),
            dev.pocketagent.llm.StopReason.ToolUse, dev.pocketagent.llm.Usage(1, 1, 0, 0), 1,
        )
        val client = object : dev.pocketagent.llm.ChatClient {
            override fun start(request: dev.pocketagent.llm.ChatRequest) = object : dev.pocketagent.llm.PendingTurn {
                override fun await() = turn
                override fun cancel() {}
            }
        }
        return ModelDisplayPlanner(client, "m", "zh")
    }
}
