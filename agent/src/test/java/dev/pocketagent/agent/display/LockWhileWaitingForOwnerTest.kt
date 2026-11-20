package dev.pocketagent.agent.display

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Clock
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationStamp
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.FlowResult
import dev.pocketagent.engine.TaskState
import dev.pocketagent.obstacle.HumanReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W1d + W2a together: the one case neither rule alone covers.
 *
 * The owner is asked something, and while they are away the phone locks. Both waits are "somebody else's time",
 * so neither may be charged to the run, and resuming must re-read the screen **after** the phone is usable —
 * acting on the screen from before the lock would dispatch onto a dark panel, where the platform drops the touch.
 *
 * The two rules are implemented as one pause ([PausableClock], now depth-counted) and one ordering, which is what
 * this replay pins: with a naive implementation, the inner wait's resume ends the outer wait's pause and the run
 * loses the seconds it was supposed to keep.
 */
class LockWhileWaitingForOwnerTest {

    private val pkg = "com.android.settings"
    private val display = 4

    private fun element(ref: String, label: String) = Element(
        ref = ref,
        role = ElementRole.BUTTON,
        label = label,
        pkg = pkg,
        windowId = 7,
        bounds = Bounds(0, 0, 50, 50),
        actionable = true,
        displayId = display,
    )

    private fun screen(generation: Long, label: String) = Observation(
        taskId = "task",
        epoch = 1,
        capturedAt = generation * 100,
        generation = generation,
        contentVersion = generation,
        incarnation = "lease",
        displayId = display,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 7, displayId = display)),
        elements = listOf(element("net", label)),
    )

    private class Gate : DisplayActionSubmitter {
        val submissions = mutableListOf<ActionRequest>()
        override fun submit(request: ActionRequest, plannedAt: ObservationStamp): FlowResult {
            submissions += request
            return FlowResult(TaskState.COMPLETED, ActionResult(ActionStatus.COMPLETED, "ok"))
        }
    }

    private class Time(var now: Long = 0L)

    /** A wait that spends wall time, like a person does, then answers. */
    private class SlowWait(
        private val time: Time,
        private val takesMs: Long,
        private val answer: OwnerAnswer,
        /** Runs between "the owner is away" and "the owner answered": here, the phone locking and unlocking. */
        private val meanwhile: () -> Unit = {},
    ) : WaitForOwner {
        var asked: Pair<HumanReason?, String?>? = null

        override suspend fun await(reason: HumanReason?, question: String?, timeoutMs: Long): OwnerAnswer {
            asked = reason to question
            time.now += takesMs
            meanwhile()
            return answer
        }
    }

    /** A device gate whose phone locks during the owner's wait and is unlocked before the loop asks. */
    private class LockingGate(private val time: Time, private val lockForMs: Long) : DeviceGateHook {
        var calls = 0
        private var lockedAt: Long? = null

        fun lock() {
            lockedAt = time.now
        }

        override suspend fun awaitUsable(): DeviceGateAnswer {
            calls++
            val locked = lockedAt
            if (locked == null) return DeviceGateAnswer.Ready
            // Still locked: this is the wait that must not cost the run anything.
            val until = locked + lockForMs
            if (time.now < until) {
                val spent = until - time.now
                time.now = until
                lockedAt = null
                return DeviceGateAnswer.Waited
            }
            lockedAt = null
            return DeviceGateAnswer.Waited
        }
    }

    @Test
    fun answeringWhileThePhoneLocksCostsNoBudgetAndTheScreenIsReadAgainFirst() = kotlinx.coroutines.runBlocking {
        val time = Time()
        val gate = Gate()
        val lockingGate = LockingGate(time, lockForMs = 200_000L)
        // The owner takes five minutes to answer, then the phone is locked for another few minutes before it is
        // unlocked. All of that is other people's time; the run may spend thirty seconds of its own.
        val wait = SlowWait(time, takesMs = 300_000L, answer = OwnerAnswer.Handled) { lockingGate.lock() }

        var planCalls = 0
        var reads = 0
        val plannedAgainst = mutableListOf<Long>()
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 6, maxDurationMs = 30_000L, maxIdenticalObservations = 100),
            clock = object : Clock {
                override fun now(): Long = time.now
            },
            // Each read is a new screen (the caption the app repaints): the identical-screen rule is about a screen
            // that stopped changing, and this replay is about the turns around two waits, not about that verdict.
            observe = { reads++; screen(reads.toLong(), "Internet $reads") },
            stamp = { screen(reads.toLong(), "Internet $reads").stamp() },
            settle = { reads++; screen(reads.toLong(), "Internet $reads") },
            planner = DisplayPlanner { _, nodes, _ ->
                planCalls++
                plannedAgainst += time.now
                if (planCalls == 1) DisplayTool.AskUser("which account?") else DisplayTool.Done("sent")
            },
            submitter = gate,
            displayId = display,
            packageName = pkg,
            route = null,
            emit = { },
            deviceGate = lockingGate,
            waitForOwner = wait,
        )

        val result = loop.run("send the message")

        assertEquals(LoopResult.Done("sent"), result)
        // Both waits happened, and neither was charged: 500 s of wall time against a 30 s budget. The gate is
        // asked once per turn (before every model call), which is why this counts turns, not waits.
        assertTrue("the gate was asked before each turn: ${lockingGate.calls}", lockingGate.calls >= 2)
        assertTrue("the owner was asked", wait.asked != null)
        assertTrue("wall time is far past the budget: ${time.now}ms", time.now >= 500_000L)
        // The second plan was made *after* the unlock, not against the screen from before it.
        assertEquals(2, planCalls)
        assertEquals("the screen was re-read and the turn was spent planning again", 2, plannedAgainst.size)
        assertTrue(
            "planning happened after the lock was cleared",
            plannedAgainst[1] >= 300_000L + 200_000L,
        )
        assertEquals("nothing was tapped", 0, gate.submissions.size)
    }

    @Test
    fun aPhoneThatLocksWhileTheOwnerIsAwayAndStaysLockedEndsTheRunLocked() = kotlinx.coroutines.runBlocking {
        // The run cannot act on a phone nobody unlocked. It must end with the lock as its reason, not with "the
        // model said nothing useful" or a spent budget.
        val time = Time()
        val gate = Gate()
        val wait = SlowWait(time, takesMs = 60_000L, answer = OwnerAnswer.Handled)
        var planCalls = 0
        var reads = 0
        val loop = DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 6, maxDurationMs = 30_000L, maxIdenticalObservations = 100),
            clock = object : Clock {
                override fun now(): Long = time.now
            },
            // A screen that keeps changing, so the identical-screen rule cannot be what ends this run: the lock is.
            observe = { reads++; screen(reads.toLong(), "Internet $reads") },
            stamp = { screen(reads.toLong(), "Internet $reads").stamp() },
            settle = { reads++; screen(reads.toLong(), "Internet $reads") },
            planner = DisplayPlanner { _, _, _ ->
                planCalls++
                if (planCalls == 1) DisplayTool.AskUser("which account?") else DisplayTool.Tap("net")
            },
            submitter = gate,
            displayId = display,
            packageName = pkg,
            route = null,
            emit = { },
            deviceGate = DeviceGateHook { DeviceGateAnswer.Blocked },
            waitForOwner = wait,
        )

        val result = loop.run("send the message")

        assertEquals(LoopHandback.LOCKED, (result as LoopResult.HandedBack).reason)
        // The gate is asked *before* the model, so a phone that is locked from the first turn never reaches a plan
        // at all — which is the point: no turn is spent planning against a screen nobody can see.
        assertEquals("no turn was spent on a locked phone", 0, planCalls)
        assertTrue("nothing may be dispatched onto a locked phone", gate.submissions.isEmpty())
    }

    @Test
    fun thePauseSurvivesNestingSoNeitherWaitEndsTheOther() {
        // The unit-level rule behind the replays: a pause inside a pause must hold until *both* are done. Without
        // the count, the inner resume clears the outer pause and the outer wait's remaining seconds are charged.
        val time = Time()
        val clock = object : Clock {
            override fun now(): Long = time.now
        }
        val pausable = PausableClock(clock)
        pausable.pause()          // the owner's wait begins
        time.now += 1_000
        pausable.pause()          // the phone locked inside that wait
        time.now += 5_000
        pausable.resume()         // the phone unlocked; the owner is still thinking
        assertEquals("still paused: nothing counts while somebody else is deciding", 0L, pausable.budgetNow())
        time.now += 2_000
        pausable.resume()         // the owner answered
        assertEquals("eight seconds passed, none of them the agent's", 0L, pausable.budgetNow())
        time.now += 500
        assertEquals("time counts again once nobody is being waited on", 500L, pausable.budgetNow())
    }
}
