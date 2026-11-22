package dev.pocketagent.agent.display

import dev.pocketagent.agent.vision.BoundFrame
import dev.pocketagent.agent.vision.FrameGeometry
import dev.pocketagent.agent.vision.FrameOutcome
import dev.pocketagent.agent.vision.FrameRefusalKind
import dev.pocketagent.agent.vision.ScreenEvidence
import dev.pocketagent.agent.vision.VisionAccess
import dev.pocketagent.agent.vision.VisionFallback
import dev.pocketagent.agent.vision.VisionLocator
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

/**
 * M06b oracle: a page with neither a tree nor readable text is offered a proven screenshot and exactly three
 * tools; a page with either one spends no vision request; a refused frame stays NO_VIEW; a located point reaches
 * the same DispatchGate as any other action.
 */
class DisplayAgentLoopVisionTest {

    private val pkg = "com.android.settings"
    private val display = 4

    private fun observation(
        generation: Long = 1L,
        elements: List<Element> = emptyList(),
    ) = Observation(
        taskId = "task",
        epoch = 1,
        capturedAt = 0L,
        generation = generation,
        contentVersion = generation,
        incarnation = "lease",
        displayId = display,
        windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 7, displayId = display)),
        elements = elements,
    )

    private fun element() = Element(
        ref = "wifi",
        role = ElementRole.BUTTON,
        label = "Internet",
        pkg = pkg,
        windowId = 7,
        bounds = Bounds(0, 0, 50, 50),
        actionable = true,
        displayId = display,
    )

    private fun stamp(obs: Observation) = ObservationStamp(
        obs.taskId, obs.epoch, obs.displayId, obs.incarnation, obs.generation, obs.contentVersion,
    )

    private fun proven(obs: Observation): FrameOutcome = FrameOutcome.Proven(
        BoundFrame(
            sample = FrameSample(byteArrayOf(1), 1080, 2400, shareable = true),
            stamp = stamp(obs),
            leaseId = "lease-1",
            windowId = "7",
            capturedAtMs = 0L,
            geometry = FrameGeometry(1080, 2400),
        ),
    )

    private class Gate : DisplayActionSubmitter {
        val submissions = mutableListOf<ActionRequest>()
        override fun submit(request: ActionRequest, plannedAt: ObservationStamp): FlowResult =
            FlowResult(TaskState.COMPLETED, ActionResult(ActionStatus.COMPLETED, "ok")).also {
                submissions += request
            }
    }

    /** Answers locate on the first vision turn, then finishes, so two calls and one action are enough. */
    private class Planner : DisplayPlanner, TextScreenPlanner, VisionPlanner {
        var visionCalls = 0
        override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>) =
            DisplayTool.Wait

        override suspend fun nextFromText(
            userText: String,
            lines: List<OcrLineView>,
            quality: dev.pocketagent.agent.display.ocr.TreeCheck?,
            done: List<String>,
        ) = DisplayTool.Wait

        override suspend fun nextVision(userText: String, done: List<String>, context: TurnContext): DisplayTool {
            visionCalls++
            return if (visionCalls == 1) DisplayTool.Locate("the Wi-Fi switch", "Internet")
            else DisplayTool.Done("ok")
        }
    }

    private fun vision(asks: MutableList<String>, now: () -> Long) = VisionFallback(
        enabled = { true },
        now = now,
        size = { 1080 to 2400 },
        resolve = {
            VisionAccess.Resolution.Ready("fake/model", ask = { prompt, _ ->
                asks += prompt
                if (prompt.contains("Yes or No")) "Yes" else """{"bbox":[100,200,300,400],"seen":"Internet"}"""
            })
        },
        crop = { _, _ -> byteArrayOf(9) },
    )

    private fun loop(
        obs: Observation,
        planner: DisplayPlanner,
        gate: Gate,
        asks: MutableList<String> = mutableListOf(),
        now: () -> Long = { 0L },
        bound: (Observation) -> FrameOutcome = ::proven,
    ): DisplayAgentLoop {
        var current = obs
        val vision = vision(asks, now)
        return DisplayAgentLoop(
            clock = object : dev.pocketagent.contracts.Clock {
                override fun now(): Long = now()
            },
            observe = { current },
            stamp = { stamp(current) },
            settle = { current },
            planner = planner,
            submitter = gate,
            displayId = display,
            packageName = pkg,
            route = null,
            emit = { },
            ocrFallback = { null },
            vision = vision,
            visionBound = {
                boundAsked = true
                bound(it)
            },
            visionLease = { "lease-1" },
        )
    }

    private var boundAsked = false

    @Test
    fun emptyTreeAndOcrWithProvenFrameOffersOnlyLocateAskDone() = kotlinx.coroutines.runBlocking {
        val asks = mutableListOf<String>()
        val gate = Gate()
        val planner = Planner()
        val result = loop(observation(), planner, gate, asks).run("turn off wifi")
        assertTrue("the chat answers", result is LoopResult.Done)
        assertEquals("a vision screen offers exactly locate / done / ask_user", listOf("locate", "done", "ask_user"),
            ModelDisplayPlanner.VISION_TOOLS.map { it.name })
        assertEquals("the planner was asked in the vision vocabulary", 2, planner.visionCalls)
        assertEquals("look and confirmation reached the provider", 2, asks.size)
    }

    @Test
    fun treeOrOcrPresentMakesZeroVisionRequests() = kotlinx.coroutines.runBlocking {
        val asks = mutableListOf<String>()
        val gate = Gate()
        val result = loop(
            observation(elements = listOf(element())),
            DisplayPlanner { _, _, _ -> DisplayTool.Done("ok") },
            gate,
            asks,
        ).run("what is this page")
        assertTrue(result is LoopResult.Done)
        assertTrue("a readable page spends no vision request", asks.isEmpty())
        assertTrue("and does not even ask for a bound frame", !boundAsked)
        assertTrue(gate.submissions.isEmpty())
    }

    @Test
    fun refusedFrameStaysNoView() = kotlinx.coroutines.runBlocking {
        val asks = mutableListOf<String>()
        val gate = Gate()
        var t = 0L
        val result = loop(
            observation(),
            PlaneFallback(),
            gate,
            asks,
            now = { t += 5_000; t },
            bound = { FrameOutcome.Refused(FrameRefusalKind.SENSITIVE_FIELD) },
        ).run("turn off wifi")
        assertTrue("an unreadable page is handed back", result is LoopResult.HandedBack)
        assertTrue("nothing was sent", asks.isEmpty())
        assertTrue("and nothing was tapped", gate.submissions.isEmpty())
    }

    @Test
    fun locateCandidateGoesThroughDispatchGate() = kotlinx.coroutines.runBlocking {
        val asks = mutableListOf<String>()
        val gate = Gate()
        val result = loop(observation(), Planner(), gate, asks).run("turn off wifi")
        assertTrue(result is LoopResult.Done)
        val request = gate.submissions.singleOrNull()
        assertTrue("the vision point reached the gate", request != null)
        assertEquals(ActionParams.TapAt(200, 300), request!!.params)
        assertEquals("and the request names the observed app window", pkg, request.target.pkg)
        assertEquals(7, request.target.windowId)
        assertEquals(display, request.target.displayId)
    }

    /** A planner that never offers locate, for the refused-frame path. */
    private class PlaneFallback : DisplayPlanner, TextScreenPlanner, VisionPlanner {
        override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>) =
            DisplayTool.Wait

        override suspend fun nextFromText(
            userText: String,
            lines: List<OcrLineView>,
            quality: dev.pocketagent.agent.display.ocr.TreeCheck?,
            done: List<String>,
        ) = DisplayTool.Wait

        override suspend fun nextVision(userText: String, done: List<String>, context: TurnContext) =
            DisplayTool.Wait
    }
}
