package dev.pocketagent.agent.display

import dev.pocketagent.agent.vision.VisionFallback
import dev.pocketagent.agent.vision.VisionGate
import dev.pocketagent.agent.vision.VisionLocator
import dev.pocketagent.agent.vision.VisionProviders
import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.ObservationStamp
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.FlowResult
import dev.pocketagent.engine.TaskState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W1e: what happens between a confirmed box and a tap — and everything that must happen instead of one.
 *
 * The locator's job is to decide whether the box is credible. This class is about the step that receives it:
 * a tap may only be dispatched as `TAP_XY`, carrying the observation the box was found on, and only when the locator
 * confirmed it. A box that failed, a page that refused the picture, a screen that moved during the two model calls
 * and a host with no vision fallback all end as "no tap", with the model told why.
 */
class SightTapTest {

    private val pkg = "com.android.settings"
    private val display = 7
    private val stamp = ObservationStamp(
        taskId = "task",
        epoch = 1,
        displayId = display,
        incarnation = "lease",
        generation = 11,
        contentVersion = 11,
    )

    private val lines = listOf(
        OcrLineView("Internet", 200, 300),
        OcrLineView("Wi-Fi", 200, 400),
    )

    private fun view() = DisplayPlanningView.fromText(
        stamp = stamp,
        packageName = pkg,
        windowId = 77,
        windowType = WindowType.APPLICATION,
        displayId = display,
        lines = lines,
    )

    private fun ok() = FlowResult(TaskState.COMPLETED, ActionResult(ActionStatus.COMPLETED, "ok"))

    /** The planner's one answer, in the vocabulary a text view supports. */
    private fun planner(tool: DisplayTool) = object : DisplayPlanner, TextScreenPlanner {
        override suspend fun next(userText: String, nodes: List<PlanningNode>, done: List<String>) = DisplayTool.Wait
        override suspend fun nextFromText(
            userText: String,
            lines: List<OcrLineView>,
            quality: dev.pocketagent.agent.display.ocr.TreeCheck?,
            done: List<String>,
        ) = tool
    }

    private class RecordingSubmitter {
        val requests = mutableListOf<Pair<ActionRequest, ObservationStamp>>()
        val submitter = DisplayActionSubmitter { request, plannedAt ->
            requests += request to plannedAt
            FlowResult(TaskState.COMPLETED, ActionResult(ActionStatus.COMPLETED, "ok"))
        }
    }

    private fun step(
        tool: DisplayTool,
        submitter: DisplayActionSubmitter,
        sight: (suspend (DisplayPlanningView, String, String?) -> VisionFallback.Outcome)? = null,
    ) = DisplayAgentStep(planner = planner(tool), submitter = submitter, sight = sight)

    @Test
    fun `words that are on screen are tapped without asking the picture`() = runBlocking {
        val recorded = RecordingSubmitter()
        var looked = 0
        val result = step(
            DisplayTool.TapBySight("Internet"),
            recorded.submitter,
            sight = { _, _, _ ->
                looked++
                VisionFallback.Outcome.NoPicture("should not be asked")
            },
        ).run("do it", view(), "vd-1", 10L, { stamp })

        assertEquals("no picture was spent on text the OCR already had", 0, looked)
        val (request, plannedAt) = recorded.requests.single()
        assertEquals(ActionParams.TapAt(200, 300), request.params)
        assertEquals("the observation the line came from travels with the tap", stamp, plannedAt)
        assertEquals(11L, request.observationGeneration)
        assertEquals("tapText:Internet", (result as DisplayStepResult.Submitted).line)
    }

    @Test
    fun `a confirmed box is dispatched as a coordinate tap on the views observation`() = runBlocking {
        val recorded = RecordingSubmitter()
        val found = VisionFallback.Outcome.Found(
            x = 432,
            y = 876,
            confirmed = true,
            unverified = true,
            box = VisionLocator.Box(400, 800, 464, 952),
        )
        val result = step(
            DisplayTool.TapBySight("蓝色开关", label = "Wi-Fi"),
            recorded.submitter,
            sight = { _, wanted, label ->
                assertEquals("蓝色开关", wanted)
                assertEquals("Wi-Fi", label)
                found
            },
        ).run("do it", view(), "vd-2", 10L, { stamp })

        val (request, plannedAt) = recorded.requests.single()
        assertEquals("the locator's original-pixel centre", ActionParams.TapAt(432, 876), request.params)
        assertEquals("no element is named by a sight tap", "", request.target.ref)
        assertEquals(pkg, request.target.pkg)
        assertEquals(display, request.target.displayId)
        assertEquals(11L, request.observationGeneration)
        assertEquals(stamp, plannedAt)
        assertTrue(result is DisplayStepResult.Submitted)
    }

    @Test
    fun `an unconfirmed box never reaches the gate`() = runBlocking {
        val recorded = RecordingSubmitter()
        val result = step(
            DisplayTool.TapBySight("发送"),
            recorded.submitter,
            sight = { _, _, _ ->
                VisionFallback.Outcome.NotFound(VisionLocator.Reason.NOT_CONFIRMED)
            },
        ).run("do it", view(), "vd-3", 10L, { stamp })

        assertTrue("nothing may be submitted", recorded.requests.isEmpty())
        val failed = result as DisplayStepResult.SightFailed
        assertEquals("发送", failed.text)
        assertEquals("not_confirmed", failed.reason)
    }

    @Test
    fun `a sensitive page is refused and reported, not tapped`() = runBlocking {
        val recorded = RecordingSubmitter()
        val result = step(
            DisplayTool.TapBySight("密码"),
            recorded.submitter,
            sight = { _, _, _ -> VisionFallback.Outcome.Skipped(VisionGate.Reason.PROTECTED) },
        ).run("do it", view(), "vd-4", 10L, { stamp })

        assertTrue(recorded.requests.isEmpty())
        assertEquals("protected", (result as DisplayStepResult.SightFailed).reason)
    }

    @Test
    fun `a host without a vision fallback says so instead of waiting silently`() = runBlocking {
        val recorded = RecordingSubmitter()
        val result = step(DisplayTool.TapBySight("发送"), recorded.submitter, sight = null)
            .run("do it", view(), "vd-5", 10L, { stamp })

        assertTrue(recorded.requests.isEmpty())
        assertEquals("no_vision", (result as DisplayStepResult.SightFailed).reason)
    }

    @Test
    fun `a screen that moved while the picture was asked about is re-read, not tapped`() = runBlocking {
        var current = stamp
        val recorded = RecordingSubmitter()
        val result = step(
            DisplayTool.TapBySight("发送"),
            recorded.submitter,
            sight = { _, _, _ ->
                // Two model calls take seconds; the owner can move the screen in between.
                current = stamp.copy(generation = 12, contentVersion = 12)
                VisionFallback.Outcome.Found(1, 2, confirmed = true, unverified = false, box = VisionLocator.Box(0, 0, 3, 4))
            },
        ).run("do it", view(), "vd-6", 10L, { current })

        assertEquals(DisplayStepResult.Refresh, result)
        assertTrue("a stale point must not reach the gate", recorded.requests.isEmpty())
    }

    @Test
    fun `no provider configured is reported as a reason, not a crash`() = runBlocking {
        val recorded = RecordingSubmitter()
        val result = step(
            DisplayTool.TapBySight("发送"),
            recorded.submitter,
            sight = { _, _, _ ->
                VisionFallback.Outcome.NotConfigured(VisionProviders.Unavailable.NO_VISION_PROVIDER)
            },
        ).run("do it", view(), "vd-7", 10L, { stamp })

        assertTrue(recorded.requests.isEmpty())
        assertEquals("no_vision_provider", (result as DisplayStepResult.SightFailed).reason)
    }

    @Test
    fun `an index tap still uses its line and never names an element`() = runBlocking {
        val recorded = RecordingSubmitter()
        val result = step(DisplayTool.TapText(1, 0, 0), recorded.submitter)
            .run("do it", view(), "vd-8", 10L, { stamp })

        val (request, _) = recorded.requests.single()
        assertEquals(ActionParams.TapAt(200, 400), request.params)
        assertEquals("tapText:Wi-Fi", (result as DisplayStepResult.Submitted).line)
        assertNull(request.target.activity)
    }
}
