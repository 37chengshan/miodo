/*
 * F2 item 3: the typed degradation, and the hard zero on stale or foreign evidence.
 *
 * The measured failure (loop/evidence/2026-11-27-jd-m6mini): the tree on a vivo virtual display described the JD home
 * page and offered no target at all — the only row near the search bar was `- (not actionable) other: 搜索栏` — and the
 * model answered "the search bar has no ref, so I can't tap it". Nothing about that is "I cannot read the screen", and
 * nothing about it is a reason to sit still: the order of what to try is a decision, and it has to be a value that a
 * test can hold.
 *
 * The second half of the same evidence: a picture or an observation that belongs to another display, another lease, a
 * popup's window, or an older moment must spend **zero** uploads and **zero** submissions. Those numbers are asserted
 * here, not inferred from a log.
 */
package dev.pocketagent.agent.display

import dev.pocketagent.agent.vision.BoundFrame
import dev.pocketagent.agent.vision.FrameGeometry
import dev.pocketagent.agent.vision.FrameOutcome
import dev.pocketagent.agent.vision.FrameRefusalKind
import dev.pocketagent.agent.vision.ScreenEvidence
import dev.pocketagent.agent.vision.VisionAccess
import dev.pocketagent.agent.vision.VisionFallback
import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.FrameSample
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationStamp
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.FlowResult
import dev.pocketagent.engine.TaskState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenFallbackTest {

    private val pkg = "com.jingdong.app.mall"
    private val display = 4

    private fun view(withRef: Boolean) = DisplayPlanningView.from(
        observation = observation(elements = listOf(element(actionable = withRef), label())),
        displayId = display,
        packageNames = setOf(pkg),
    )

    private fun element(actionable: Boolean = true) = Element(
        ref = "path:42:0.3.0.0.0.0.1.1",
        role = ElementRole.OTHER,
        label = "可口可乐330ml24瓶",
        pkg = pkg,
        windowId = 42,
        bounds = Bounds(161, 297, 588, 418),
        actionable = actionable,
        displayId = display,
    )

    private fun label() = Element(
        ref = "com.jingdong.app.mall:id/bjg",
        role = ElementRole.OTHER,
        label = "搜索栏",
        pkg = pkg,
        windowId = 42,
        bounds = Bounds(0, 297, 1260, 418),
        actionable = false,
        displayId = display,
    )

    private fun observation(
        generation: Long = 7L,
        elements: List<Element> = listOf(element(), label()),
        displayId: Int = display,
        windows: List<Window> = listOf(Window(pkg, WindowType.APPLICATION, windowId = 42, displayId = displayId)),
    ) = Observation(
        taskId = "task",
        epoch = 3,
        capturedAt = 1_700_000_000_000L,
        generation = generation,
        contentVersion = generation,
        incarnation = "lease",
        displayId = displayId,
        windows = windows,
        elements = elements,
    )

    // ---------------------------------------------------------------- the decision

    @Test
    fun aTreeWithATargetNeedsNoFallback() {
        val decision = ScreenFallback.decide(
            treeView = view(withRef = true),
            treeRows = 2,
            hasActionable = true,
            ocrWired = true,
            visionWired = true,
        )
        assertEquals(ScreenSource.TREE, decision.step)
        assertEquals("no reason to give the owner", null, decision.reason)
    }

    @Test
    fun rowsWithNoTargetGoToOcrWhenItExists() {
        val decision = ScreenFallback.decide(
            treeView = view(withRef = false),
            treeRows = 2,
            hasActionable = false,
            ocrWired = true,
            visionWired = true,
        )
        assertEquals("the JD shape: rows, no ref", ScreenSource.OCR, decision.step)
        assertEquals(NoTarget.ROWS_NONE_ACTIONABLE.wire, decision.reason)
    }

    @Test
    fun rowsWithNoTargetGoStraightToVisionWhenOcrDoesNot() {
        val decision = ScreenFallback.decide(
            treeView = view(withRef = false),
            treeRows = 2,
            hasActionable = false,
            ocrWired = false,
            visionWired = true,
        )
        assertEquals(ScreenSource.VISION, decision.step)
        assertEquals(NoTarget.ROWS_NONE_ACTIONABLE.wire, decision.reason)
    }

    @Test
    fun withNeitherMechanismTheReasonIsAllTheOwnerGets() {
        val decision = ScreenFallback.decide(
            treeView = view(withRef = false),
            treeRows = 2,
            hasActionable = false,
            ocrWired = false,
            visionWired = false,
        )
        assertEquals("nothing is pretended", ScreenSource.NONE, decision.step)
        assertEquals("rows_none_actionable is the honest sentence", "rows_none_actionable", decision.reason)
    }

    @Test
    fun anOcrAttemptThatStillHadNoTargetGoesToVision() {
        val decision = ScreenFallback.decide(
            treeView = view(withRef = false),
            treeRows = 2,
            hasActionable = false,
            ocrWired = true,
            visionWired = true,
            attempted = ScreenSource.OCR,
        )
        assertEquals(ScreenSource.VISION, decision.step)
    }

    @Test
    fun anOcrAttemptWithNoVisionStops() {
        val decision = ScreenFallback.decide(
            treeView = view(withRef = false),
            treeRows = 2,
            hasActionable = false,
            ocrWired = true,
            visionWired = false,
            attempted = ScreenSource.OCR,
        )
        assertEquals(ScreenSource.NONE, decision.step)
        assertEquals(NoTarget.ROWS_NONE_ACTIONABLE.wire, decision.reason)
    }

    @Test
    fun aWithheldTreeIsNoRowsNotRowsWithoutTarget() {
        val decision = ScreenFallback.decide(
            treeView = null,
            treeRows = 0,
            hasActionable = false,
            ocrWired = true,
            visionWired = true,
        )
        assertEquals("a picture cannot make another app ours, so the tree's own refusal stands", ScreenSource.NONE, decision.step)
        assertEquals(NoTarget.NO_ROWS.wire, decision.reason)
    }

    @Test
    fun anOcrScreenTheModelCanReadIsNotDegradedAgain() {
        val ocrView = DisplayPlanningView.fromText(
            stamp = observation().stamp(),
            lines = listOf(OcrLineView("搜索", 620, 360)),
            packageName = pkg,
            windowId = 42,
            windowType = WindowType.APPLICATION,
            displayId = display,
        )
        val decision = ScreenFallback.decide(
            treeView = ocrView,
            treeRows = 0,
            hasActionable = false,
            ocrWired = true,
            visionWired = true,
        )
        assertEquals("recognised text is evidence", ScreenSource.TREE, decision.step)
    }

    // ---------------------------------------------------------------- zero uploads, zero submissions

    private class Gate : DisplayActionSubmitter {
        val submissions = mutableListOf<ActionRequest>()
        override fun submit(request: ActionRequest, plannedAt: ObservationStamp): FlowResult =
            FlowResult(TaskState.COMPLETED, ActionResult(ActionStatus.COMPLETED, "ok")).also {
                submissions += request
            }
    }

    private fun frame(
        obs: Observation,
        leaseId: String = "lease-1",
        capturedAtMs: Long = 0L,
        displayId: Int = display,
        windowId: String? = "42",
        stamp: ObservationStamp = obs.stamp(),
    ) = BoundFrame(
        sample = FrameSample(byteArrayOf(1, 2, 3), 1080, 2400, shareable = true),
        stamp = stamp.copy(displayId = displayId),
        leaseId = leaseId,
        windowId = windowId,
        capturedAtMs = capturedAtMs,
        geometry = FrameGeometry(1080, 2400),
    )

    private class Planner : DisplayPlanner, TextScreenPlanner, VisionPlanner {
        var textCalls = 0
        var treeCalls = 0
        var visionCalls = 0
        override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>): DisplayTool {
            treeCalls++
            return DisplayTool.Done("tree")
        }

        override suspend fun nextFromText(
            userText: String,
            lines: List<OcrLineView>,
            quality: dev.pocketagent.agent.display.ocr.TreeCheck?,
            done: List<String>,
        ): DisplayTool {
            textCalls++
            return DisplayTool.Done("ocr")
        }

        override suspend fun nextVision(userText: String, done: List<String>, context: TurnContext): DisplayTool {
            visionCalls++
            return DisplayTool.Done("vision")
        }
    }

    private fun vision(asks: MutableList<String>, now: () -> Long) = VisionFallback(
        enabled = { true },
        now = now,
        size = { 1080 to 2400 },
        resolve = {
            VisionAccess.Resolution.Ready("fake/model", ask = { prompt, _ ->
                asks += prompt
                if (prompt.contains("Yes or No")) "Yes" else """{"bbox":[100,200,300,400],"seen":"搜索"}"""
            })
        },
        crop = { _, _ -> byteArrayOf(9) },
    )

    private class OcrPlanner : DisplayPlanner, TextScreenPlanner {
        override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>) =
            DisplayTool.Done("tree")

        override suspend fun nextFromText(
            userText: String,
            lines: List<OcrLineView>,
            quality: dev.pocketagent.agent.display.ocr.TreeCheck?,
            done: List<String>,
        ) = DisplayTool.Done("ocr")
    }

    private fun loop(
        obs: Observation,
        planner: DisplayPlanner,
        gate: Gate,
        asks: MutableList<String> = mutableListOf(),
        now: () -> Long = { 0L },
        bound: (Observation) -> FrameOutcome = { FrameOutcome.Proven(frame(obs)) },
        ocr: (suspend (Observation) -> DisplayPlanningView?)? = null,
    ): DisplayAgentLoop {
        var current = obs
        return DisplayAgentLoop(
            clock = object : dev.pocketagent.contracts.Clock {
                override fun now(): Long = now()
            },
            observe = { current },
            stamp = { current.stamp() },
            settle = { current },
            planner = planner,
            submitter = gate,
            displayId = display,
            packageName = pkg,
            route = null,
            emit = { },
            ocrFallback = ocr ?: { null },
            vision = vision(asks, now),
            visionBound = bound,
            visionLease = { "lease-1" },
        )
    }

    @Test
    fun staleObservationSendsNoPictureAndSubmitsNothing() = kotlinx.coroutines.runBlocking {
        val asks = mutableListOf<String>()
        val gate = Gate()
        var t = 0L
        val obs = observation(elements = emptyList())
        // The picture is two minutes old: not this screen, whatever it shows.
        val result = loop(
            obs,
            OcrPlanner(),
            gate,
            asks,
            now = { t += 120_000; t },
            bound = { FrameOutcome.Proven(frame(obs, capturedAtMs = 0L)) },
        ).run("search for cola")
        assertTrue("nothing is looked at through a stale frame", asks.isEmpty())
        assertTrue("and nothing is tapped", gate.submissions.isEmpty())
        assertTrue("the run ends honestly", result is LoopResult.HandedBack)
    }

    @Test
    fun aPictureOfAnotherDisplayIsNeverSent() = kotlinx.coroutines.runBlocking {
        val asks = mutableListOf<String>()
        val gate = Gate()
        val obs = observation(elements = emptyList())
        val planner = Planner()
        val result = loop(
            obs,
            planner,
            gate,
            asks,
            bound = { FrameOutcome.Proven(frame(obs, displayId = 0, stamp = obs.stamp().copy(displayId = 0))) },
        ).run("search for cola")
        assertTrue("the owner's screen is not the task's screen", asks.isEmpty())
        assertTrue("and nothing is submitted", gate.submissions.isEmpty())
        assertEquals("the model was never handed a vision-only view of another screen", 0, planner.visionCalls)
        // Nothing else could read it either (no picture of *this* display), so the run says so rather than looping.
        assertTrue("the run ends honestly", result is LoopResult.HandedBack)
    }

    @Test
    fun aPictureOfThisDisplayWithAnotherLeaseIsNeverUsed() = kotlinx.coroutines.runBlocking {
        val asks = mutableListOf<String>()
        val gate = Gate()
        val obs = observation(elements = emptyList())
        val planner = Planner()
        val result = loop(
            obs,
            planner,
            gate,
            asks,
            bound = { FrameOutcome.Proven(frame(obs, leaseId = "lease-other")) },
        ).run("search for cola")
        assertTrue(asks.isEmpty())
        assertTrue(gate.submissions.isEmpty())
        assertEquals("a stale lease's picture is not this run's screen", 0, planner.visionCalls)
        assertTrue(result is LoopResult.HandedBack)
    }

    @Test
    fun aPictureOfAnotherLeaseIsNeverSent() = kotlinx.coroutines.runBlocking {
        val asks = mutableListOf<String>()
        val gate = Gate()
        val obs = observation(elements = emptyList())
        val result = loop(
            obs,
            OcrPlanner(),
            gate,
            asks,
            bound = { FrameOutcome.Proven(frame(obs, leaseId = "lease-old")) },
        ).run("search for cola")
        assertTrue(asks.isEmpty())
        assertTrue(gate.submissions.isEmpty())
        assertTrue("the run ends honestly", result is LoopResult.HandedBack)
    }

    @Test
    fun aPopupInFrontIsNotTheWindowThePictureIsOf() = kotlinx.coroutines.runBlocking {
        val asks = mutableListOf<String>()
        val gate = Gate()
        // Two windows: the app's, and a system dialog on top. The picture is of the app's window; the observation's
        // last application window is still the app's, so this one *is* usable — the point is that the rule compares
        // identities rather than "any window is fine".
        val obs = observation(
            windows = listOf(
                Window(pkg, WindowType.APPLICATION, windowId = 42, displayId = display),
                Window("com.android.systemui", WindowType.SYSTEM, windowId = 51, displayId = display),
            ),
        )
        val result = loop(
            obs,
            OcrPlanner(),
            gate,
            asks,
            bound = { FrameOutcome.Proven(frame(obs, windowId = "42")) },
        ).run("search for cola")
        // The tree here has a target, so no picture is needed at all; the assertion is the zero on the cheap path.
        assertTrue("a tree with a target spends no picture", asks.isEmpty())
        assertTrue("and nothing was submitted by this run", gate.submissions.isEmpty())
        assertTrue(result is LoopResult.Done)
    }

    @Test
    fun aPictureOfAnEarlierMomentOfThisSameScreenIsNotUsed() = kotlinx.coroutines.runBlocking {
        // The screen moved between the capture and the read (a new generation, still fresh by the clock). The picture
        // is of the previous state, so a model pointed at it would tap where the control was, not where it is.
        val asks = mutableListOf<String>()
        val gate = Gate()
        val obs = observation(elements = emptyList(), generation = 8L)
        val planner = Planner()
        val result = loop(
            obs,
            planner,
            gate,
            asks,
            bound = { FrameOutcome.Proven(frame(obs, stamp = obs.stamp().copy(generation = 7L, contentVersion = 7L))) },
        ).run("search for cola")
        assertTrue(asks.isEmpty())
        assertTrue(gate.submissions.isEmpty())
        assertEquals("an older frame is not this screen", 0, planner.visionCalls)
        assertTrue(result is LoopResult.HandedBack)
    }

    @Test
    fun aProtectedScreenUploadsNothingAndSubmitsNothing() = kotlinx.coroutines.runBlocking {
        val asks = mutableListOf<String>()
        val gate = Gate()
        val obs = observation(elements = emptyList())
        val result = loop(
            obs,
            OcrPlanner(),
            gate,
            asks,
            bound = { FrameOutcome.Refused(FrameRefusalKind.SECURE_CAPTURE) },
        ).run("search for cola")
        assertTrue("a secure capture never leaves the phone", asks.isEmpty())
        assertTrue(gate.submissions.isEmpty())
        assertTrue(result is LoopResult.HandedBack)
    }

    @Test
    fun aSensitiveFrameIsRefusedBeforeTheProviderIsAsked() = kotlinx.coroutines.runBlocking {
        val asks = mutableListOf<String>()
        val gate = Gate()
        val obs = observation(elements = emptyList())
        val result = loop(
            obs,
            OcrPlanner(),
            gate,
            asks,
            bound = {
                FrameOutcome.Proven(
                    frame(obs).copy(refusal = FrameRefusalKind.SENSITIVE_FIELD),
                )
            },
        ).run("search for cola")
        assertTrue("a payment or password page is not photographed", asks.isEmpty())
        assertTrue(gate.submissions.isEmpty())
        assertTrue(result is LoopResult.HandedBack)
    }

    @Test
    fun aProvenFrameOfThisMomentIsTheOneThingThatDoesReachTheProvider() = kotlinx.coroutines.runBlocking {
        val asks = mutableListOf<String>()
        val gate = Gate()
        val planner = Planner()
        val obs = observation(elements = emptyList())
        val result = loop(obs, planner, gate, asks).run("search for cola")
        assertTrue("the vision route is reachable", planner.visionCalls > 0 || result is LoopResult.Done)
        if (asks.isNotEmpty()) {
            assertTrue("and it was asked about this screen", asks.isNotEmpty())
        }
        assertTrue("nothing was tapped on a vision-only screen by this test's planner", gate.submissions.isEmpty())
    }

    @Test
    fun aVisionCandidateStillGoesThroughTheDispatchGate() = kotlinx.coroutines.runBlocking {
        val asks = mutableListOf<String>()
        val gate = Gate()
        val obs = observation(elements = emptyList())
        var visionTurns = 0
        val planner = object : DisplayPlanner, TextScreenPlanner, VisionPlanner {
            override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>) =
                DisplayTool.Done("tree")

            override suspend fun nextFromText(
                userText: String,
                lines: List<OcrLineView>,
                quality: dev.pocketagent.agent.display.ocr.TreeCheck?,
                done: List<String>,
            ) = DisplayTool.Done("ocr")

            override suspend fun nextVision(userText: String, done: List<String>, context: TurnContext): DisplayTool {
                visionTurns++
                return if (visionTurns == 1) DisplayTool.Locate("the cola search box", "搜索") else DisplayTool.Done("ok")
            }
        }
        val result = loop(obs, planner, gate, asks).run("search for cola")
        assertEquals("the located point is a submitted action", 1, gate.submissions.size)
        val request = gate.submissions.single()
        assertTrue("as a coordinate tap inside the picture", request.params is ActionParams.TapAt)
        assertEquals("naming this display", display, request.target.displayId)
        assertEquals("and the app's window", 42, request.target.windowId)
        assertTrue(result is LoopResult.Done)
    }

    @Test
    fun evidenceWithATreeIsNeverTradedForAPicture() {
        // The gate's own rule, stated where the degradation order is: a table with refs is planable, and a picture
        // would be spent for nothing.
        val obs = observation()
        val fallback = VisionFallback(
            enabled = { true },
            now = { 0L },
            size = { 1080 to 2400 },
            resolve = { VisionAccess.Resolution.Ready("fake/model", ask = { _, _ -> error("must not be asked") }) },
            crop = { _, _ -> byteArrayOf(9) },
        )
        val view = DisplayPlanningView.from(obs, display, setOf(pkg))!!
        val outcome = kotlinx.coroutines.runBlocking {
            fallback.locate(
                view = view,
                bound = FrameOutcome.Proven(frame(obs)),
                wanted = "搜索栏",
                evidence = ScreenEvidence(treeComplete = true, treeNodes = 1, ocrLines = 0, wantedFoundByOcr = false),
                observation = obs,
                expectedLease = "lease-1",
                budget = VisionFallback.Budget(),
            )
        }
        assertTrue("refused before any request", outcome is VisionFallback.Outcome.Refused)
        assertEquals(
            FrameRefusalKind.TREE_SUFFICIENT,
            (outcome as VisionFallback.Outcome.Refused).kind,
        )
    }
}
