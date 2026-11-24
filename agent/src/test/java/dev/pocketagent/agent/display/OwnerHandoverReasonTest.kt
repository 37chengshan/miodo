package dev.pocketagent.agent.display

import dev.pocketagent.agent.WaitingForOwner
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
import dev.pocketagent.obstacle.HumanReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * c16b: what the owner's answer after a hand-over may and may not change.
 *
 * Three rules, and the narrowness of each was the review's point:
 *  - **F2, reverted deliberately.** `reasonFor` stays nullable. A non-null catch-all made
 *    `awaitOwner(question ?: reason?.let(reasonText) ?: BlockedCopy.key(gateDetail))` prefer the vague
 *    "this needs you" over BlockedCopy's specific sentence ("the element is gone", "the app in front changed").
 *    BlockedCopy was the c10 fix and is the right owner of that sentence; the test below proves the real path still
 *    produces it.
 *  - **F3① stays**: "handled it" on a screen whose signature has not changed tells the model, under its own bound.
 *  - **F3② is narrow now**: the app is brought back only from the owner's answer, never from a blind or blank read.
 *    A cold start's first frames are blind, so pulling there would launch apps on every slow page.
 */
class OwnerHandoverReasonTest {

    private val pkg = "com.android.settings"
    private val own = "dev.pocketagent.appui.proto"
    private val display = 4

    private fun element(ref: String, label: String, pkgName: String = pkg) = Element(
        ref = ref, role = ElementRole.BUTTON, label = label, pkg = pkgName, windowId = 7,
        bounds = Bounds(0, 0, 500, 120), actionable = true, displayId = display,
    )

    private fun screen(generation: Long = 1L, label: String = "About phone") = Observation(
        taskId = "t", epoch = 1, capturedAt = generation * 100L, generation = generation,
        contentVersion = generation, incarnation = "lease", displayId = display,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 7, displayId = display)),
        elements = listOf(element("about", label)),
    )

    /** A display that has not drawn the app yet: no window, nothing readable — a cold start's first frames. */
    private fun blank(generation: Long = 1L) = Observation(
        taskId = "t", epoch = 1, capturedAt = generation * 100L, generation = generation,
        contentVersion = generation, incarnation = "lease", displayId = display,
        windows = emptyList(), elements = emptyList(),
    )

    /** Our own window in front: the case the pull-back exists for. */
    private fun ours(generation: Long = 1L) = Observation(
        taskId = "t", epoch = 1, capturedAt = generation * 100L, generation = generation,
        contentVersion = generation, incarnation = "lease", displayId = display,
        windows = listOf(Window(own, WindowType.APPLICATION, windowId = 9, displayId = display)),
        elements = listOf(element("x", "our row", own)),
    )

    private fun Observation.stamp() = ObservationStamp(
        taskId, epoch, displayId, incarnation, generation, contentVersion,
    )

    /** A gate that refuses with [reason] and asks for the owner. */
    private class RefusingGate(var reason: String) : DisplayActionSubmitter {
        val submissions = mutableListOf<ActionRequest>()

        override fun submit(request: ActionRequest, plannedAt: ObservationStamp): FlowResult {
            submissions += request
            return FlowResult(TaskState.NEEDS_OWNER, ActionResult(ActionStatus.NOT_DISPATCHED, reason))
        }
    }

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
        afterAnswer: (suspend (pkg: String) -> Unit)? = null,
        clock: dev.pocketagent.contracts.Clock = object : dev.pocketagent.contracts.Clock {
            override fun now(): Long = 1_000L
        },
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
            afterAnswer = afterAnswer,
        )
    }

    private val tappingPlanner = object : DisplayPlanner {
        override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool {
            val ref = nodes.firstOrNull { it.ref != null }?.ref ?: return DisplayTool.Done("nothing")
            return DisplayTool.Tap(ref)
        }
    }

    // ---- F2 reverted: the wait's reason is the four named kinds or null, and BlockedCopy keeps the sentence ---

    @Test
    fun anUnnamedRefusalReachesTheWaitWithNoReasonSoBlockedCopyCanSpeak() = kotlinx.coroutines.runBlocking {
        // The regression this guards: making reasonFor total replaced BlockedCopy's specific sentence with one vague
        // "this needs you". A null reason is what lets EngineSession's detail chain fall through to BlockedCopy.
        val wait = RecordingWait(listOf(OwnerAnswer.FinishedMyself))
        loop(RefusingGate("sensitive_field"), tappingPlanner, wait).run("do it")

        assertEquals("one wait", 1, wait.asked.size)
        val (reason, question) = wait.asked.single()
        assertNull("an unnamed refusal must reach the wait as null, not a catch-all", reason)
        assertNull("and it is not a question, so no reply box", question)
    }

    @Test
    fun aCaptchaStillReachesTheWaitAsItsOwnKind() = kotlinx.coroutines.runBlocking {
        val wait = RecordingWait(listOf(OwnerAnswer.FinishedMyself))
        loop(RefusingGate("captcha"), tappingPlanner, wait).run("do it")

        assertEquals(HumanReason.CAPTCHA, wait.asked.single().first)
    }

    // ---- F3①: "handled it" on an unchanged screen tells the model, and is bounded -------------------------

    @Test
    fun pressingHandledOnAnUnchangedScreenTellsTheModelAndIsBounded() = kotlinx.coroutines.runBlocking {
        val wait = RecordingWait(listOf(OwnerAnswer.Handled, OwnerAnswer.Handled, OwnerAnswer.Handled))
        val prompts = mutableListOf<String>()
        val recording = object : DisplayPlanner {
            override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool {
                prompts += userText
                val ref = nodes.firstOrNull { it.ref != null }?.ref ?: return DisplayTool.Done("nothing")
                return DisplayTool.Tap(ref)
            }
        }
        val loop = loop(RefusingGate("sensitive_field"), recording, wait)

        val result = loop.run("do it")

        assertTrue("the loop asked more than once: ${wait.asked.size}", wait.asked.size >= 2)
        assertTrue(
            "the model is told the screen did not change: ${prompts.size} requests",
            prompts.any { it.contains("has not changed", ignoreCase = true) },
        )
        assertTrue("and the run ends on its own bound rather than looping: $result", result !is LoopResult.Done)
    }

    @Test
    fun aTypedAnswerDoesNotTriggerTheUnchangedNotice() = kotlinx.coroutines.runBlocking {
        // A person typing an answer is a conversation, not "I handled the screen": the notice would tell the model
        // the screen is stuck when the owner never claimed to have touched it.
        val wait = RecordingWait(listOf(OwnerAnswer.Said("the work account"), OwnerAnswer.FinishedMyself))
        val prompts = mutableListOf<String>()
        val recording = object : DisplayPlanner {
            override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool {
                prompts += userText
                val ref = nodes.firstOrNull { it.ref != null }?.ref ?: return DisplayTool.Done("nothing")
                return DisplayTool.Tap(ref)
            }
        }
        loop(RefusingGate("sensitive_field"), recording, wait).run("do it")

        assertTrue(
            "a typed answer is not a claim about the screen: $prompts",
            prompts.none { it.contains("has not changed", ignoreCase = true) },
        )
    }

    @Test
    fun aSettleThatLandsOnAnotherAppIsNotAnUnchangedScreen() = kotlinx.coroutines.runBlocking {
        // "Unchanged" means *this* screen. A settle that lands on a different screen — another label, another
        // window — is a change, and telling the model "nothing changed" would be false and would send it looking for
        // an explanation of a screen it is not on. The signature comparison must include what the screen says.
        val wait = RecordingWait(listOf(OwnerAnswer.Handled, OwnerAnswer.FinishedMyself))
        val prompts = mutableListOf<String>()
        val recording = object : DisplayPlanner {
            override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool {
                prompts += userText
                val ref = nodes.firstOrNull { it.ref != null }?.ref ?: return DisplayTool.Done("nothing")
                return DisplayTool.Tap(ref)
            }
        }
        var read = 0
        loop(RefusingGate("sensitive_field"), recording, wait, frames = {
            // Every read is a *different* page of the task's app: the owner's work is visible in the words.
            read++
            screen(read.toLong(), "About phone $read")
        }).run("do it")

        assertTrue("a changed screen is not a stall: $prompts", prompts.none { it.contains("has not changed", ignoreCase = true) })
    }

    // ---- F3② narrow: only the owner's answer may bring the app back ---------------------------------------

    @Test
    fun aColdStartWithNothingToReadNeverAsksForTheAppOrTheOwner() = kotlinx.coroutines.runBlocking {
        // The requirement's own test, and the one c16's implementation failed: a cold start spends several reads
        // with no view at all. That must be an ordinary wait — no launch, no card — and the run must recover when
        // the page finally paints.
        var pulls = 0
        var reads = 0
        val wait = RecordingWait(listOf(OwnerAnswer.Handled))
        val loop = loop(
            RefusingGate("sensitive_field"),
            object : DisplayPlanner {
                override suspend fun next(
                    userText: String,
                    nodes: List<PlanningNode>,
                    done: List<String>,
                ): DisplayTool = DisplayTool.Done("painted")
            },
            wait,
            frames = {
                reads++
                // The first reads are a display that has not drawn the app yet; the fifth has content.
                if (reads <= 4) blank(reads.toLong()) else screen(reads.toLong(), "About phone")
            },
            afterAnswer = {
                pulls++
            },
        )

        val result = loop.run("do it")

        assertEquals("no launch on a cold start", 0, pulls)
        assertEquals("and nobody was asked about a phone that was merely loading", 0, wait.asked.size)
        assertTrue("the run recovered once the page painted: $result", result is LoopResult.Done)
    }

    @Test
    fun ourOwnWindowAfterAnAnswerIsBroughtBackOnce() = kotlinx.coroutines.runBlocking {
        // The case the hook exists for: the owner answered and is still in our window.
        var pulls = 0
        var answered = false
        var generation = 1L
        var reads = 0
        // The gate refuses every time, so the second answer finishes it: this test is about the launch, not the loop.
        val wait = RecordingWait(listOf(OwnerAnswer.Handled, OwnerAnswer.FinishedMyself))
        val loop = loop(
            RefusingGate("sensitive_field"),
            // It must *act* first: the gate refuses, the card opens, the owner answers. A planner that answers
            // straight away never reaches a wait at all.
            tappingPlanner,
            wait,
            // The run starts on the task's app; the owner answers while sitting in our window, and the hook puts
            // the app back. That is the measured sequence — not "our window is in front from the first read".
            frames = {
                reads++
                // Before the answer: the task's app. While unanswered: our window (the owner is still in it). After
                // the hook moved it: the task's app again.
                if (answered) screen(generation++, "About phone")
                else if (reads >= 3) ours(generation++)
                else screen(generation++, "About phone")
            },
            afterAnswer = {
                pulls++
                answered = true
            },
        )

        loop.run("do it")

        assertEquals("brought back exactly once, after the answer", 1, pulls)
    }

    @Test
    fun theAppBroughtBackIsTheOneTheRunIsOnNow() = kotlinx.coroutines.runBlocking {
        // c17 item 2. `open_app` moves the run, and the owner's answer must bring back the app the run is on now, not
        // the plan's original package — the coordinator measured the old wiring pulling the app it had left.
        var askedFor: String? = null
        val wait = RecordingWait(listOf(OwnerAnswer.Handled, OwnerAnswer.FinishedMyself))
        val loop = loop(
            RefusingGate("sensitive_field"),
            tappingPlanner,
            wait,
            frames = { screen(2, "About phone") },
            afterAnswer = { pkg -> askedFor = pkg },
        )

        loop.run("do it")

        // No swap happened in this run, so the answer is the run's own package. What this pins is that the hook is
        // *told* which app, which the old no-argument signature could not express at all.
        assertEquals(pkg, askedFor)
    }
}
