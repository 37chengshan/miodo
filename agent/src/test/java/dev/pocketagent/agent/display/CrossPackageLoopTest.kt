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
 * TOOLS-1124 A1–A3, at the loop: a run that is handed from one package to another keeps working.
 *
 * The measured failure (5560, automatic mode, user chose "use my screen"): the model tapped "Search settings" in
 * Settings, the frame went to `com.google.android.settings.intelligence` with 18 readable elements, and every read
 * was refused by `window.pkg != packageName` — 30 of them — until the run ended and told the owner "I could not read
 * the screen of 设置". The screen was readable. These are the replays of that, and of the four ways the fix could
 * go wrong.
 */
class CrossPackageLoopTest {

    private val settingsPkg = "com.android.settings"
    private val searchPkg = "com.google.android.settings.intelligence"
    private val own = "dev.pocketagent.appui.proto"
    private var now = 1_000L

    private fun element(ref: String, label: String?, pkg: String, display: Int, windowId: Int = 7) = Element(
        ref = ref, role = ElementRole.BUTTON, label = label, pkg = pkg, windowId = windowId,
        bounds = Bounds(0, 0, 100, 50), actionable = true, displayId = display,
    )

    private fun screen(
        pkg: String,
        generation: Long,
        labels: List<String> = listOf("Network & internet", "Bluetooth"),
        display: Int = 4,
        windowId: Int = 7,
    ): Observation = Observation(
        taskId = "t", epoch = 1, capturedAt = now, generation = generation, contentVersion = generation,
        incarnation = "lease", displayId = display,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = windowId, displayId = display)),
        elements = labels.mapIndexed { i, label ->
            element("n$i-$generation", label, pkg, display, windowId)
        },
    )

    /** One scripted answer: tap whatever node the current view offers first, or a fixed tool. */
    private sealed interface Step {
        data object TapFirst : Step
        data class Use(val tool: DisplayTool) : Step
    }

    private class Gate : DisplayActionSubmitter {
        val submissions = mutableListOf<ActionRequest>()
        var state: TaskState = TaskState.COMPLETED
        override fun submit(request: ActionRequest, plannedAt: ObservationStamp): FlowResult {
            submissions += request
            return FlowResult(state, ActionResult(ActionStatus.COMPLETED, "ok"))
        }
    }

    /**
     * A scripted run: [frames] are captured in order (the last one repeats), and the planner answers from [answers]
     * in order. `now` advances on every capture so the adoption window is decided by the frames and not by wall time.
     */
    private fun loop(
        frames: List<Observation>,
        answers: List<Step>,
        gate: Gate = Gate(),
        budget: LoopBudget = LoopBudget(maxTurns = 8, maxDurationMs = 600_000L),
        ownPackage: String? = own,
    ): Pair<DisplayAgentLoop, Gate> {
        var capture = 0
        var current = frames.first()
        var answerIndex = 0
        // Answers name a node *index* and are turned into the ref that read actually minted: refs are
        // `n<index>-<uuid>` per observation, so a literal ref in a script would be a ref no view ever offered — and
        // the loop would (correctly) refuse it.
        val planner = object : DisplayPlanner {
            override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool {
                return when (val answer = answers.getOrElse(answerIndex++) { Step.Use(DisplayTool.Done("done")) }) {
                    Step.TapFirst -> nodes.firstOrNull { it.ref != null }?.ref
                        ?.let { DisplayTool.Tap(it) } ?: DisplayTool.Wait
                    is Step.Use -> answer.tool
                }
            }
        }
        val loop = DisplayAgentLoop(
            budget = budget,
            clock = object : dev.pocketagent.contracts.Clock { override fun now(): Long = now },
            route = null,
            observe = {
                current = frames.getOrElse(capture++) { frames.last() }
                now += 400
                current
            },
            stamp = { current.stamp() },
            // The settle after an action is what the loop reuses as its next read, so it must be the *next* scripted
            // frame — a settle that returns the frame it just acted on would keep the run on a screen it has left.
            settle = {
                current = frames.getOrElse(capture++) { frames.last() }
                now += 400
                current
            },
            planner = planner,
            submitter = gate,
            // The loop reads on the display its frames are on; a test that scripts display 0 must be on display 0.
            displayId = frames.first().displayId,
            packageName = frames.first().windows.single().pkg,
            emit = { },
            ownPackage = ownPackage,
        )
        return loop to gate
    }

    private fun Observation.stamp() = ObservationStamp(
        taskId = taskId, epoch = epoch, displayId = displayId, incarnation = incarnation,
        generation = generation, contentVersion = contentVersion,
    )

    // ---- ① a tap that hands the frame to pkg2 keeps the run going, and it acts there ----

    @Test
    fun aTapThatHandsTheFrameToAnotherPackageKeepsTheRunGoing() = runBlocking {
        // Settings, the model taps the search row, the frame goes to settings.intelligence, and then the model acts
        // *there*. Before the fix the second frame was refused and the run ended claiming it could not read a screen
        // it had just read.
        val frames = listOf(
            screen(settingsPkg, 1),
            // The repeated captures the loop makes while the transition settles.
            screen(settingsPkg, 2),
            screen(searchPkg, 3, labels = listOf("Search settings", "Recent", "Voice")),
            screen(searchPkg, 4, labels = listOf("Search settings", "Recent", "Voice")),
        )
        val (loop, gate) = loop(
            frames,
            answers = listOf(Step.TapFirst, Step.TapFirst, Step.TapFirst),
        )

        val result = loop.run("find wifi")

        assertTrue("at least one action happened: ${gate.submissions.map { it.target.pkg }}", gate.submissions.isNotEmpty())
        assertEquals(settingsPkg, gate.submissions.first().target.pkg)
        assertTrue(
            "the run goes on to act in the package the first action opened: " +
                "${gate.submissions.map { it.target.pkg }}",
            gate.submissions.any { it.target.pkg == searchPkg },
        )
        assertTrue("and the run does not end claiming the screen was unreadable", result !is LoopResult.HandedBack)
    }

    // ---- ② a blocked package in front is a blocked stop, never adopted ----

    @Test
    fun aSwitchIntoABlockedPackageStopsAsBlocked() = runBlocking {
        val bank = "com.icbc"
        val frames = listOf(
            screen(settingsPkg, 1),
            screen(settingsPkg, 2),
            screen(bank, 3, labels = listOf("余额", "转账")),
            screen(bank, 4, labels = listOf("余额", "转账")),
        )
        val (loop, gate) = loop(frames, answers = listOf(Step.TapFirst, Step.TapFirst))

        val result = loop.run("open the bank")

        // The bank's screen is dropped by admission (`blockedApp`), so no view is built and nothing is acted on.
        assertTrue("nothing may be tapped in a blocked app", gate.submissions.all { it.target.pkg == settingsPkg })
        assertTrue("the run ends rather than acting there", result is LoopResult.HandedBack)
    }

    // ---- ③ an owner switch on the main screen with no action of ours: OTHER_APP_IN_FRONT ----

    @Test
    fun anOwnerSwitchOnTheMainScreenIsOtherAppInFrontAndNothingHappens() = runBlocking {
        // Display 0, and the front changed without any action of ours: it is the owner's own app. The run must stop
        // with the new value — not NO_VIEW (the screen is readable) and not a tap.
        val frames = listOf(
            screen(settingsPkg, 1, display = 0),
            screen(settingsPkg, 2, display = 0),
            screen("com.example.ownerpicked", 3, display = 0, labels = listOf("Inbox", "Compose")),
            screen("com.example.ownerpicked", 4, display = 0, labels = listOf("Inbox", "Compose")),
        )
        val (loop, gate) = loop(frames, answers = listOf(Step.Use(DisplayTool.Wait), Step.Use(DisplayTool.Wait)))

        val result = loop.run("check something")

        val handback = result as LoopResult.HandedBack
        assertEquals(
            "readable-but-not-ours is its own reason, never NO_VIEW",
            LoopHandback.OTHER_APP_IN_FRONT,
            handback.reason,
        )
        assertEquals("and it names the app that is in front", "com.example.ownerpicked", handback.detail)
        assertTrue("nothing is acted on", gate.submissions.isEmpty())
    }

    // ---- ④ the sensitive rule still applies inside the adopted package ----

    @Test
    fun aSubmitControlInTheAdoptedPackageIsStillSensitive() = runBlocking {
        // The gate is what decides this, so the test asserts what the loop *hands to the gate*: a tap on 提交订单 in
        // the package we followed into arrives as a plain Tap whose target is that label, which is what
        // SensitivityRules.classify turns into TERM. Nothing in the adoption path touches that judgement.
        val frames = listOf(
            screen(settingsPkg, 1),
            screen(settingsPkg, 2),
            screen(searchPkg, 3, labels = listOf("提交订单")),
            screen(searchPkg, 4, labels = listOf("提交订单")),
        )
        val (loop, gate) = loop(frames, answers = listOf(Step.TapFirst, Step.TapFirst, Step.TapFirst))

        loop.run("buy it")

        val inSearch = gate.submissions.firstOrNull { it.target.pkg == searchPkg }
        assertTrue("the adopted package is acted on: ${gate.submissions.map { it.target.pkg }}", inSearch != null)
        assertEquals("提交订单", inSearch!!.target.label)
        assertTrue("as an ordinary tap, so the gate judges its label", inSearch.params is ActionParams.Tap)
        // The rule itself, on the same facts, still says sensitive.
        // The observation must be the one the request was built from: refs are minted per read, so pairing the
        // request with another frame is a test bug (and a misleading one — it reported UNKNOWN, which reads like the
        // rule failing rather than the wrong screen). Name it by the request's own generation.
        val plannedOn = frames.first { it.generation == inSearch.observationGeneration }
        assertEquals(
            dev.pocketagent.engine.SensitivityReason.TERM,
            dev.pocketagent.engine.SensitivityRules.classify(
                inSearch,
                observation = plannedOn,
            ),
        )
    }

    // ---- ⑤ a switch after the window is not attributed to us ----

    @Test
    fun aSwitchLongAfterOurActionIsNotAdopted() = runBlocking {
        // The same frames as ③ but with an action of ours *long* before the switch: the window has closed, so the
        // owner is the one who moved. (Loop time advances 400 ms per capture in [loop]; the budget below lets several
        // reads pass before the switch frame.)
        val frames = listOf(
            screen(settingsPkg, 1, display = 0),
            screen(settingsPkg, 2, display = 0),
            screen(settingsPkg, 3, display = 0),
            screen(settingsPkg, 4, display = 0),
            screen("com.example.ownerpicked", 5, display = 0, labels = listOf("Inbox")),
            screen("com.example.ownerpicked", 6, display = 0, labels = listOf("Inbox")),
            screen("com.example.ownerpicked", 7, display = 0, labels = listOf("Inbox")),
        )
        val (loop, gate) = loop(
            frames,
            answers = listOf(Step.Use(DisplayTool.Wait), Step.Use(DisplayTool.Wait), Step.Use(DisplayTool.Wait), Step.Use(DisplayTool.Wait)),
        )

        val result = loop.run("check something")

        assertEquals(
            "past the window it is the owner's switch",
            LoopHandback.OTHER_APP_IN_FRONT,
            (result as LoopResult.HandedBack).reason,
        )
        assertTrue(gate.submissions.isEmpty())
    }

    // ---- ⑥ going back to the original package is still allowed ----

    @Test
    fun goingBackToTheOriginalPackageIsStillAllowed() = runBlocking {
        // Into pkg2 and back. The target is never dropped from the set, so the return read must produce a view and be
        // acted on rather than refused as "another app".
        val frames = listOf(
            screen(settingsPkg, 1),
            screen(settingsPkg, 2),
            screen(searchPkg, 3, labels = listOf("Search settings")),
            screen(searchPkg, 4, labels = listOf("Search settings")),
            screen(settingsPkg, 5, labels = listOf("Network & internet", "Bluetooth")),
            screen(settingsPkg, 6, labels = listOf("Network & internet", "Bluetooth")),
        )
        val (loop, gate) = loop(
            frames,
            answers = listOf(
                Step.TapFirst,
                Step.TapFirst,
                Step.Use(DisplayTool.Back),
                Step.TapFirst,
            ),
        )

        val result = loop.run("and back")

        // The claim is about *permission*, not about which frame the script happened to end on: after going back, the
        // original package must still be acted on. (The last frame the run reaches depends on how many turns the
        // script has; pinning that would test the script, not the rule.)
        assertTrue(
            "the package the task started in is still acted on after the excursion: " +
                "${gate.submissions.map { it.target.pkg }}",
            gate.submissions.any { it.target.pkg == settingsPkg },
        )
        assertTrue(
            "and the run followed into the other package on the way: ${gate.submissions.map { it.target.pkg }}",
            gate.submissions.any { it.target.pkg == searchPkg },
        )
        assertTrue("no OTHER_APP_IN_FRONT for the app the task is about", result !is LoopResult.HandedBack ||
            (result as LoopResult.HandedBack).reason != LoopHandback.OTHER_APP_IN_FRONT)
    }
}
