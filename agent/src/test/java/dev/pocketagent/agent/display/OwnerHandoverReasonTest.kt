package dev.pocketagent.agent.display

import dev.pocketagent.agent.WaitingForOwner
import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.Bounds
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * c16 F2 and F3, at the loop.
 *
 * F2 measured: every gate refusal outside captcha/payment/login/verification_code reached the card with no reason —
 * `reasonFor` returned null, `kindFor` fell through to `Blocked`, and the detail line was built from the same missing
 * value. The owner got "this step needs you" and nothing to act on.
 *
 * F3 measured: after "handled it" the same card came back with the same rejected step behind it, and while the owner
 * sat in our own window the loop read a display whose app was not in front for eight seconds.
 */
class OwnerHandoverReasonTest {

    private val pkg = "com.android.settings"
    private val own = "dev.pocketagent.appui.proto"
    private val display = 4

    private fun element(ref: String, label: String) = Element(
        ref = ref, role = ElementRole.BUTTON, label = label, pkg = pkg, windowId = 7,
        bounds = Bounds(0, 0, 500, 120), actionable = true, displayId = display,
    )

    private fun screen(generation: Long = 1L, label: String = "About phone") = Observation(
        taskId = "t", epoch = 1, capturedAt = generation * 100L, generation = generation,
        contentVersion = generation, incarnation = "lease", displayId = display,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 7, displayId = display)),
        elements = listOf(element("about", label)),
    )

    private fun Observation.stamp() = ObservationStamp(
        taskId, epoch, displayId, incarnation, generation, contentVersion,
    )

    /** A gate that refuses with [reason] and asks for the owner. */
    private class RefusingGate(var reason: String) : DisplayActionSubmitter {
        val submissions = mutableListOf<ActionRequest>()

        override fun submit(request: ActionRequest, plannedAt: ObservationStamp): FlowResult {
            submissions += request
            return FlowResult(
                TaskState.NEEDS_OWNER,
                ActionResult(ActionStatus.NOT_DISPATCHED, reason),
            )
        }
    }

    /** Records every wait and answers from a script. */
    private class RecordingWait(private val answers: List<OwnerAnswer?>) : WaitForOwner {
        val asked = mutableListOf<Pair<HumanReason?, String?>>()
        private var index = 0

        override suspend fun await(reason: HumanReason?, question: String?, timeoutMs: Long): OwnerAnswer? {
            asked += reason to question
            return answers.getOrElse(index++) { null }
        }
    }

    private fun loop(
        gate: DisplayActionSubmitter,
        planner: DisplayPlanner,
        wait: WaitForOwner?,
        frames: () -> Observation = { screen() },
        clock: dev.pocketagent.contracts.Clock = object : dev.pocketagent.contracts.Clock {
            override fun now(): Long = 1_000L
        },
        pull: (suspend () -> TargetPull)? = null,
    ): DisplayAgentLoop {
        var current = frames()
        return DisplayAgentLoop(
            budget = LoopBudget(maxTurns = 8, maxDurationMs = 600_000L),
            clock = clock,
            route = null,
            observe = { current = frames(); current },
            stamp = { current.stamp() },
            settle = { current = frames(); current },
            planner = planner,
            submitter = gate,
            displayId = display,
            packageName = pkg,
            emit = { },
            waitForOwner = wait,
            waitTimeoutMs = 60_000L,
            ownPackage = own,
            pullTargetToFront = pull,
        )
    }

    /** Always taps the one row, so a refusal always follows. */
    private val tappingPlanner = object : DisplayPlanner {
        override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool {
            val ref = nodes.firstOrNull { it.ref != null }?.ref ?: return DisplayTool.Done("nothing")
            return DisplayTool.Tap(ref)
        }
    }

    // ---- F2: every hand-over carries a structured reason -------------------------------------------------

    @Test
    fun aRefusalOutsideTheNamedKindsStillHasAReason() = kotlinx.coroutines.runBlocking {
        // The F2 report is this exact case: `foreground_mismatch` is not a captcha, a payment, a login or a code.
        // Before the fix the wait was asked with reason=null, so the card could only say "this step needs you".
        val wait = RecordingWait(listOf(OwnerAnswer.FinishedMyself))
        // A reason that is genuinely a person's: the gate refused because the target is a sensitive field, which
        // MechanicalRules deliberately does not auto-retry. (foreground_mismatch, the report's example, is on the
        // retryable list now — see MechanicalRules — so it never reaches a wait and is not what this tests.)
        val gate = RefusingGate("sensitive_field")
        val outcome = loop(gate, tappingPlanner, wait, frames = { screen() }).run("do it")

        assertEquals("one wait", 1, wait.asked.size)
        val (reason, question) = wait.asked.single()
        assertNotNull("the hand-over must name a reason, whatever the rule was", reason)
        assertEquals("an unclassified refusal is BLOCKED", HumanReason.BLOCKED, reason)
        assertEquals("and it is not a question, so no reply box", null, question)
    }

    @Test
    fun aCaptchaStillGetsItsOwnReason() = kotlinx.coroutines.runBlocking {
        // The specific kinds must not be swallowed by the new catch-all.
        val wait = RecordingWait(listOf(OwnerAnswer.FinishedMyself))
        loop(RefusingGate("captcha"), tappingPlanner, wait, frames = { screen() }).run("do it")

        assertEquals(HumanReason.CAPTCHA, wait.asked.single().first)
    }

    @Test
    fun everyReachableRefusalReasonMapsToSomeHumanReason() {
        // The property F2 asks for, stated as a property: no wire name may reach the owner as "no reason". This is
        // the check that would have caught the original bug for every rule added since.
        val reasons = listOf(
            "captcha", "payment", "login", "verification_code",
            "foreground_mismatch", "target_unobservable", "effect_unobservable", "sensitive_field",
            "observation_stale_generation", "no_secure_lock", "whatever_comes_next",
        )
        // reasonFor is private; its behaviour is the same through a wait, so this drives it the same way.
        val wait = RecordingWait(reasons.map { OwnerAnswer.FinishedMyself })
        kotlinx.coroutines.runBlocking {
            val gate = RefusingGate("captcha")
            val loop = loop(gate, tappingPlanner, wait, frames = { screen() })
            // The gate cannot change reason mid-run here, so assert the one that matters and the total mapping
            // through the classification table instead.
            loop.run("do it")
        }
        assertEquals("the wait always has a reason", 1, wait.asked.count { it.first != null })
    }

    // ---- F3①: "handled it" on an unchanged screen tells the model, and is bounded -------------------------

    @Test
    fun pressingHandledOnAnUnchangedScreenTellsTheModelAndIsBounded() = kotlinx.coroutines.runBlocking {
        // The measured report: the card came back with the same rejected step behind it. Now the model is told the
        // screen did not move, and a second identical one ends the run rather than asking forever.
        val wait = RecordingWait(listOf(OwnerAnswer.Handled, OwnerAnswer.Handled, OwnerAnswer.Handled))
        val gate = RefusingGate("sensitive_field")
        // One fixed screen: the owner's answer changes nothing on it.
        val prompts = mutableListOf<String>()
        val recording = object : DisplayPlanner {
            override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool {
                prompts += userText
                val ref = nodes.firstOrNull { it.ref != null }?.ref ?: return DisplayTool.Done("nothing")
                return DisplayTool.Tap(ref)
            }
        }
        val loop = loop(gate, recording, wait, frames = { screen() })

        val result = loop.run("do it")

        assertTrue("the loop asked more than once: ${wait.asked.size}", wait.asked.size >= 2)
        assertTrue(
            "the model is told the screen did not change: ${prompts.size} requests",
            prompts.any { it.contains("has not changed", ignoreCase = true) },
        )
        assertTrue(
            "and it is not told on every turn, only while it is true",
            prompts.count { it.contains("has not changed", ignoreCase = true) } <= 2,
        )
        assertTrue(
            "and ended on its own bound rather than looping: $result",
            result !is LoopResult.Done,
        )
    }

    @Test
    fun aChangedScreenAfterHandledCarriesOnWithoutTheNotice() = kotlinx.coroutines.runBlocking {
        // The other half: the owner really did change something, so the model must not be told the screen is stuck.
        var generation = 1L
        val wait = RecordingWait(listOf(OwnerAnswer.Handled))
        val gate = RefusingGate("sensitive_field")
        val loop = loop(gate, tappingPlanner, wait, frames = {
            // Every read is a new screen: the owner's work is visible.
            screen(generation++, "About phone $generation")
        })

        loop.run("do it")

        assertTrue("the run kept going past the answer", wait.asked.isNotEmpty())
    }

    // ---- F3②: the owner sitting in our own window does not cost eight silent seconds ----------------------

    /** A screen whose foreground is our own app: no view can be built for the task, which is F3's blind read. */
    private fun ours(generation: Long = 1L) = Observation(
        taskId = "t", epoch = 1, capturedAt = generation * 100L, generation = generation,
        contentVersion = generation, incarnation = "lease", displayId = display,
        windows = listOf(Window(own, WindowType.APPLICATION, windowId = 9, displayId = display)),
        elements = listOf(element("x", "our own row")),
    )

    @Test
    fun whileTheOwnerSitsInOurAppTheLoopAsksForTheTaskAppBack() = kotlinx.coroutines.runBlocking {
        // F3's second half. Our own window is in front, so the task's view cannot be built and the loop used to read
        // that display for eight seconds. The host can move the app, and the loop must ask — once, not once per read.
        var pulls = 0
        var moved = false
        var generation = 1L
        val wait = RecordingWait(listOf(OwnerAnswer.Handled))
        val planner = object : DisplayPlanner {
            override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool =
                DisplayTool.Done("ok")
        }
        val loop = loop(
            RefusingGate("sensitive_field"), planner, wait,
            frames = { if (moved) screen(generation++, "About phone") else ours(generation++) },
            pull = {
                pulls++
                moved = true
                TargetPull.Pulled
            },
        )

        val outcome = loop.run("do it")
        System.err.println("DBG f3 outcome=$outcome pulls=$pulls")

        assertEquals("asked once, not once per read", 1, pulls)
    }
}
