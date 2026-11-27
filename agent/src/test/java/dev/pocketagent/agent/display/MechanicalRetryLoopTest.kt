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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TOOLS-1124 c11, at the loop: a refusal that provably had no effect is retried, not handed to the owner.
 *
 * The measured line from 5560 was `wait-owner rule=scroll_failed reason=none targetRef=…:id/search_action_bar` — a
 * scroll on a bar, turned into a card asking the owner to fix a gesture. These replays pin both halves: the refusal
 * that must never wait, and the ones that still must.
 */
class MechanicalRetryLoopTest {

    private val pkg = "com.android.settings"
    private var now = 1_000L
    private var waits = 0

    private fun element(ref: String, label: String, windowId: Int = 7) = Element(
        ref, ElementRole.LIST_ITEM, label, pkg = pkg, windowId = windowId,
        bounds = Bounds(0, 0, 1000, 120), actionable = true, displayId = 4,
    )

    private fun screen(generation: Long, labels: List<String> = listOf("Network", "Battery")) = Observation(
        taskId = "t", epoch = 1, capturedAt = now, generation = generation, contentVersion = generation,
        incarnation = "lease", displayId = 4,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 7, displayId = 4)),
        elements = labels.mapIndexed { i, l -> element("r$i-g$generation", l) },
    )

    private fun Observation.stamp() = ObservationStamp(
        taskId, epoch, displayId, incarnation, generation, contentVersion,
    )

    /** One scripted answer: act on the first offered node with [kind], or a fixed tool. */
    private sealed interface Step {
        data class ScrollFirst(val direction: ScrollDirection = ScrollDirection.FORWARD) : Step
        data object TapFirst : Step
        data object TypeFirst : Step
        data class Use(val tool: DisplayTool) : Step
    }

    /** A gate that answers with [answer] every time and records the requests it saw. */
    private class Gate(var answer: () -> FlowResult) : DisplayActionSubmitter {
        val submissions = mutableListOf<ActionRequest>()
        override fun submit(request: ActionRequest, plannedAt: ObservationStamp): FlowResult {
            submissions += request
            return answer()
        }
    }

    private fun refused(reason: String, status: ActionStatus = ActionStatus.NOT_DISPATCHED) =
        FlowResult(TaskState.HANDOFF, ActionResult(status, reason))

    private fun loop(
        frames: List<Observation>,
        answers: List<Step>,
        gate: Gate,
        budget: LoopBudget = LoopBudget(maxTurns = 12, maxDurationMs = 600_000L),
    ): DisplayAgentLoop {
        var capture = 0
        var current = frames.first()
        var index = 0
        // Answers are markers: "act on whatever the view offered" or a fixed tool. Literal refs cannot work here —
        // refs are `n<i>-<uuid>` per read, on purpose, so a scripted ref is one no view ever minted.
        val planner = object : DisplayPlanner {
            override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool {
                val first = nodes.firstOrNull { it.ref != null }?.ref
                return when (val step = answers.getOrElse(index++) { Step.Use(DisplayTool.Done("done")) }) {
                    is Step.ScrollFirst -> first?.let { DisplayTool.Scroll(it, step.direction) } ?: DisplayTool.Wait
                    Step.TapFirst -> first?.let { DisplayTool.Tap(it) } ?: DisplayTool.Wait
                    Step.TypeFirst -> first?.let { DisplayTool.Type(it, "coffee") } ?: DisplayTool.Wait
                    is Step.Use -> step.tool
                }
            }
        }
        val wait = dev.pocketagent.agent.display.WaitForOwner { reason, question, timeoutMs ->
            waits++
            OwnerAnswer.Handled
        }
        return DisplayAgentLoop(
            budget = budget,
            clock = object : dev.pocketagent.contracts.Clock { override fun now(): Long = now },
            route = null,
            observe = {
                current = frames.getOrElse(capture++) { frames.last() }
                now += 400
                current
            },
            stamp = { current.stamp() },
            settle = {
                current = frames.getOrElse(capture++) { frames.last() }
                now += 400
                current
            },
            planner = planner,
            submitter = gate,
            displayId = 4,
            packageName = pkg,
            emit = { },
            waitForOwner = wait,
        )
    }

    // ---- ① a mechanical refusal is retried, and the owner is never asked ----

    @Test
    fun aScrollFailureIsRetriedAndTheOwnerIsNeverAsked() = runBlocking {
        // The exact 5560 case.
        val gate = Gate { refused("scroll_failed") }
        val frames = listOf(screen(1), screen(2), screen(3))
        val loop = loop(
            frames,
            answers = listOf(Step.ScrollFirst(), Step.Use(DisplayTool.Done("gave up"))),
            gate = gate,
            budget = LoopBudget(maxTurns = 2, maxDurationMs = 600_000L),
        )

        val result = loop.run("scroll down")

        assertEquals("the owner must not be asked about a gesture", 0, waits)
        assertEquals("the refusal leaves the second turn for an answer", LoopResult.Done("gave up"), result)
        assertEquals("answering does not submit another gesture", 1, gate.submissions.size)
    }

    @Test
    fun aTextThatNeverLandedIsRetried() = runBlocking {
        val gate = Gate { refused("text_not_landed") }
        val frames = listOf(screen(1), screen(2), screen(3))

        val result = loop(
            frames,
            answers = listOf(Step.TypeFirst, Step.Use(DisplayTool.Done("ok"))),
            gate = gate,
        ).run("search")

        assertEquals(0, waits)
        assertTrue(result is LoopResult.Done)
    }

    // ---- ② the person's reasons still wait ----

    @Test
    fun anUnknownReasonStillWaitsForTheOwner() = runBlocking {
        // Fail-closed: the table is a whitelist, so a reason nobody classified is a person's.
        val gate = Gate { refused("some_future_refusal") }
        val loop = loop(
            listOf(screen(1), screen(2)),
            answers = listOf(Step.TapFirst),
            gate = gate,
        )

        loop.run("do something")

        assertEquals("an unclassified refusal must ask a person", 1, waits)
    }

    @Test
    fun aPaymentRefusalStillWaitsForTheOwner() = runBlocking {
        val gate = Gate { refused("payment_required") }

        loop(
            listOf(screen(1), screen(2)),
            answers = listOf(Step.TapFirst),
            gate = gate,
        ).run("pay")

        assertEquals(1, waits)
    }

    @Test
    fun anAlreadyDispatchedActionIsNeverRetriedAutomatically() = runBlocking {
        // The floor: a send whose outcome is unconfirmed must not be repeated, whatever the reason says. This is the
        // one mistake that would duplicate a real message on the owner's behalf.
        val gate = Gate { refused("scroll_failed", ActionStatus.UNKNOWN) }

        val result = loop(
            listOf(screen(1), screen(2), screen(3)),
            answers = listOf(Step.TapFirst, Step.TapFirst),
            gate = gate,
        ).run("do it")

        // The invariant is "never absorbed as mechanical": an UNKNOWN outcome takes the owner's route (a wait), which
        // is the opposite of the automatic re-read-and-retry. In this replay the fake owner answers "handled", so the
        // run carries on from the re-read — the assertion that matters is that the person was consulted at all.
        // At least one consult: the fake owner answers "handled" every time, so a run that keeps refusing keeps
        // asking — which is the owner's route, not the mechanical one. Zero is the failure this pins.
        assertTrue("an UNKNOWN outcome must go to the owner, not be retried mechanically", waits >= 1)
    }

    @Test
    fun repeatedSubmitKeysWithNoFieldAreBoundedRatherThanSpinning() = runBlocking {
        // c13b R2: a model that keeps pressing ENTER with no field on screen would otherwise spend every one of the
        // 60 turns on the same sentence. It shares the mechanical budget.
        var calls = 0
        val gate = Gate { refused("nothing_to_scroll") }
        val frames = (1..10L).map { screen(it) }
        var capture = 0
        var current = frames.first()
        val planner = object : DisplayPlanner {
            override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool {
                calls++
                return DisplayTool.PressKey(dev.pocketagent.contracts.KeySpec.ENTER)
            }
        }
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 60, maxDurationMs = 600_000L),
            clock = object : dev.pocketagent.contracts.Clock { override fun now(): Long = now },
            route = null,
            observe = { current = frames.getOrElse(capture++) { frames.last() }; now += 400; current },
            stamp = { current.stamp() },
            settle = { current = frames.getOrElse(capture++) { frames.last() }; now += 400; current },
            planner = planner,
            submitter = gate,
            displayId = 4,
            packageName = pkg,
            emit = { },
            // A screen with no editable field at all, so every attempt answers KeyNeedsField.
            waitForOwner = dev.pocketagent.agent.display.WaitForOwner { _, _, _ -> waits++; OwnerAnswer.Handled },
        )

        val result = loop.run("submit")

        // The requirement is "bounded, and not by asking a person". *Which* brake fires first is a detail of the
        // screen: an identical-screen run trips the stall detector before the mechanical budget reaches three, and
        // that is a correct stop too. What must never happen is 60 turns, or a card for the owner.
        assertTrue("it must stop well before 60 turns: $calls", calls <= 4)
        val handback = result as LoopResult.HandedBack
        assertTrue(
            "it stops as a bound, not by asking the owner: ${handback.reason}",
            handback.reason in setOf(LoopHandback.STUCK_MECHANICAL, LoopHandback.STRANDED, LoopHandback.STALLED),
        )
        assertEquals(0, waits)
    }

    // ---- ③ the bound ----

    @Test
    fun theThirdRefusalOnOneScreenEndsTheRunAsStuck() = runBlocking {
        // Three in a row on one screen: hand back with its own reason, not an infinite loop and not a card.
        val gate = Gate { refused("scroll_failed") }
        val frames = listOf(screen(1), screen(1), screen(1), screen(1), screen(1), screen(1))
        val loop = loop(
            frames,
            answers = List(8) { Step.ScrollFirst() },
            gate = gate,
        )

        val result = loop.run("scroll down")

        val handback = result as LoopResult.HandedBack
        assertEquals(LoopHandback.STUCK_MECHANICAL, handback.reason)
        assertEquals("the reason travels for the journal and the card", "scroll_failed", handback.detail)
        assertEquals("and the owner was never asked", 0, waits)
    }

    // ---- ④ the screen changing does not reset the per-run ceiling ----

    @Test
    fun sixAcrossDifferentScreensEndsTheRun() = runBlocking {
        // A row that never moves on six different screens would still be the loop spending the task's budget on
        // refusals, so the run-wide ceiling applies.
        val gate = Gate { refused("scroll_failed") }
        val frames = (1..8L).map { screen(it) }
        val loop = loop(
            frames,
            answers = List(8) { Step.ScrollFirst() },
            gate = gate,
        )

        val result = loop.run("scroll")

        assertEquals(LoopHandback.STUCK_MECHANICAL, (result as LoopResult.HandedBack).reason)
    }

    // ---- ⑤ a mechanical retry never acts on a package the run may not use ----

    @Test
    fun aMechanicalRetryStillRespectsTheAllowedPackages() = runBlocking {
        // The retry re-reads; if the new front is somebody else's app, the view refuses it and the run ends as
        // OTHER_APP_IN_FRONT rather than acting there. foreground_mismatch being "mechanical" must not become a way
        // into another package.
        val other = "com.example.ownerpicked"
        val foreign = Observation(
            taskId = "t", epoch = 1, capturedAt = now, generation = 5, contentVersion = 5,
            incarnation = "lease", displayId = 4,
            windows = listOf(Window(other, WindowType.APPLICATION, windowId = 9, displayId = 4)),
            elements = listOf(Element("x", ElementRole.BUTTON, "Buy", pkg = other, windowId = 9,
                bounds = Bounds(0, 0, 100, 100), actionable = true, displayId = 4)),
        )
        val gate = Gate { refused("foreground_mismatch") }
        val loop = loop(
            listOf(screen(1), screen(2), foreign, foreign),
            answers = List(4) { Step.TapFirst },
            gate = gate,
        )

        val result = loop.run("do it")

        assertEquals(
            "the retry must not become a way into another app",
            LoopHandback.OTHER_APP_IN_FRONT,
            (result as LoopResult.HandedBack).reason,
        )
        assertTrue("nothing was tapped in the foreign app", gate.submissions.all { it.target.pkg == pkg })
    }

    // ---- ⑥ the hint reaches the model ----

    @Test
    fun theModelIsToldWhatToDoDifferently() = runBlocking {
        // A retry without an instruction is the same attempt again. The planner sees the nudge in the next request's
        // text, so this asserts on what the second call received.
        var secondRequest: String? = null
        var calls = 0
        val gate = Gate { refused("scroll_failed") }
        val frames = listOf(screen(1), screen(2), screen(3))
        var capture = 0
        var current = frames.first()
        val planner = object : DisplayPlanner {
            override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool {
                calls++
                if (calls == 2) secondRequest = userText
                return if (calls == 1) {
                    val first = nodes.firstOrNull { it.ref != null }?.ref
                    if (first != null) DisplayTool.Scroll(first, ScrollDirection.FORWARD) else DisplayTool.Wait
                } else {
                    DisplayTool.Done("ok")
                }
            }
        }
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 8, maxDurationMs = 600_000L),
            clock = object : dev.pocketagent.contracts.Clock { override fun now(): Long = now },
            route = null,
            observe = { current = frames.getOrElse(capture++) { frames.last() }; now += 400; current },
            stamp = { current.stamp() },
            settle = { current = frames.getOrElse(capture++) { frames.last() }; now += 400; current },
            planner = planner,
            submitter = gate,
            displayId = 4,
            packageName = pkg,
            emit = { },
            waitForOwner = dev.pocketagent.agent.display.WaitForOwner { _, _, _ -> waits++; OwnerAnswer.Handled },
        )

        loop.run("scroll down")

        assertTrue("the second turn must say what went wrong: $secondRequest", secondRequest?.contains("scroll_failed") == true)
        assertTrue("and what to do instead: $secondRequest", secondRequest?.contains("cannot scroll") == true)
    }
}
