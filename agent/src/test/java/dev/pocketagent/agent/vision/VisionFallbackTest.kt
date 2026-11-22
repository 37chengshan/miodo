package dev.pocketagent.agent.vision

import dev.pocketagent.agent.display.DisplayPlanningView
import dev.pocketagent.agent.display.OcrLineView
import dev.pocketagent.contracts.FrameSample
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationStamp
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M06a oracle: an empty tree and empty OCR are *still eligible* when the frame is proven — and any unproven frame
 * is refused with a type, before a provider is resolved or a byte is sent.
 */
class VisionFallbackTest {

    private fun observation(generation: Long = 3, windowId: Int = 7, pkg: String = "dev.example") = Observation(
        taskId = "task-1",
        epoch = 1L,
        capturedAt = 1_000L,
        generation = generation,
        contentVersion = 0L,
        windows = listOf(Window(pkg = pkg, type = WindowType.APPLICATION, windowId = windowId)),
        elements = emptyList(),
    )

    private fun stamp(obs: Observation) = ObservationStamp(
        taskId = obs.taskId,
        epoch = obs.epoch,
        displayId = obs.displayId,
        incarnation = obs.incarnation,
        generation = obs.generation,
        contentVersion = obs.contentVersion,
    )

    private fun view(obs: Observation) = DisplayPlanningView.fromText(
        stamp = stamp(obs),
        packageName = "dev.example",
        windowId = 7,
        windowType = WindowType.APPLICATION,
        displayId = obs.displayId,
        lines = emptyList<OcrLineView>(),
    )

    private fun proven(
        obs: Observation,
        capturedAtMs: Long = 1_000L,
        shareable: Boolean = true,
        refusal: FrameRefusalKind? = null,
    ): FrameOutcome.Proven {
        val sample = FrameSample(
            png = byteArrayOf(0x41, 0x42),
            width = 1080,
            height = 2400,
            shareable = shareable,
            reason = refusal?.let { FrameSample.FrameRefusal(it.name.lowercase()) },
        )
        return FrameOutcome.Proven(
            BoundFrame(
                sample = sample,
                stamp = stamp(obs),
                leaseId = "lease-1",
                windowId = "7",
                capturedAtMs = capturedAtMs,
                geometry = FrameGeometry(1080, 2400),
                refusal = refusal,
            ),
        )
    }

    private fun fallback(
        asks: MutableList<String> = mutableListOf(),
        enabled: () -> Boolean = { true },
        now: () -> Long = { 1_000L },
    ) = VisionFallback(
        enabled = enabled,
        now = now,
        size = { 1080 to 2400 },
        resolve = {
            VisionAccess.Resolution.Ready("fake/model", ask = { prompt, _ ->
                asks += prompt
                if (prompt.contains("Yes or No")) "Yes" else """{"bbox":[100,200,300,400],"seen":"OK"}"""
            })
        },
        crop = { _, _ -> byteArrayOf(9) },
    )

    @Test
    fun emptyTreeAndEmptyOcrStillEligibleWhenFrameIsProven() = runBlocking {
        val asks = mutableListOf<String>()
        val obs = observation()
        val result = fallback(asks).locate(
            view = view(obs),
            bound = proven(obs),
            wanted = "Login",
            evidence = ScreenEvidence(treeComplete = false, treeNodes = 0, ocrLines = 0, wantedFoundByOcr = false),
            observation = obs,
            expectedLease = "lease-1",
            budget = VisionFallback.Budget(),
        )
        assertTrue("a proven no-tree no-OCR screen is exactly the case vision exists for", result is VisionFallback.Outcome.Found)
        val found = result as VisionFallback.Outcome.Found
        assertEquals(200, found.point.x)
        assertEquals(300, found.point.y)
        assertEquals("look and confirmation", 2, asks.size)
    }

    @Test
    fun downscaledLocateUsesOriginalPixelsForItsCropAndTap() = runBlocking {
        val obs = observation()
        val boxes = mutableListOf<VisionLocator.Box>()
        val vision = VisionFallback(
            enabled = { true },
            now = { 1_000L },
            size = { 1080 to 2400 },
            resolve = {
                VisionAccess.Resolution.Ready("fake/model") { prompt, _ ->
                    if (prompt.contains("Yes or No")) "Yes" else """{"bbox":[100,200,300,400],"seen":"OK"}"""
                }
            },
            prepareWhole = { PreparedVisionImage(it.png, 432, 960) },
            crop = { _, box -> boxes += box; byteArrayOf(9) },
        )
        val result = vision.locate(
            view(obs), proven(obs), "OK", ScreenEvidence(false, 0, 0, false), obs, "lease-1",
            VisionFallback.Budget(), expectedLabel = "OK",
        ) as VisionFallback.Outcome.Found
        assertEquals(VisionLocator.Box(250, 500, 750, 1000), boxes.single())
        assertEquals(result.box, boxes.single())
        assertEquals(500, result.point.x)
        assertEquals(750, result.point.y)
    }

    @Test
    fun switchingOffAfterTheFirstLookPreventsConfirmationAndTapping() = runBlocking {
        val asks = mutableListOf<String>()
        val obs = observation()
        val vision = fallback(asks, enabled = { asks.isEmpty() })
        val result = vision.locate(
            view(obs), proven(obs), "Login", ScreenEvidence(false, 0, 0, false), obs, "lease-1",
            VisionFallback.Budget(),
        )
        assertEquals(VisionFallback.Outcome.Refused(FrameRefusalKind.DISABLED), result)
        assertEquals(1, asks.size)
        assertTrue(!vision.available())
    }

    @Test
    fun unprovenFrameIsRefusedWithType() = runBlocking {
        val asks = mutableListOf<String>()
        val obs = observation()
        val noCapture = fallback(asks).locate(
            view(obs),
            FrameOutcome.Refused(FrameRefusalKind.NO_CAPTURE),
            "Login",
            ScreenEvidence(false, 0, 0, false),
            obs,
            "lease-1",
            VisionFallback.Budget(),
        )
        assertTrue(noCapture is VisionFallback.Outcome.Refused)
        assertEquals(FrameRefusalKind.NO_CAPTURE, (noCapture as VisionFallback.Outcome.Refused).kind)
        assertTrue("a missing capture must not reach a provider", asks.isEmpty())

        val staleAsks = mutableListOf<String>()
        val stale = fallback(staleAsks, now = { 10_000L }).locate(
            view(obs),
            proven(obs, capturedAtMs = 1_000L),
            "Login",
            ScreenEvidence(false, 0, 0, false),
            obs,
            "lease-1",
            VisionFallback.Budget(),
        )
        assertTrue(stale is VisionFallback.Outcome.Refused)
        assertEquals(FrameRefusalKind.STALE, (stale as VisionFallback.Outcome.Refused).kind)
        assertTrue("an old frame must not reach a provider", staleAsks.isEmpty())
    }

    @Test
    fun refusedPageIsTypedAndNeverSent() = runBlocking {
        val asks = mutableListOf<String>()
        val obs = observation()
        val result = fallback(asks).locate(
            view(obs),
            proven(obs, shareable = false, refusal = FrameRefusalKind.SENSITIVE_FIELD),
            "Login",
            ScreenEvidence(false, 0, 0, false),
            obs,
            "lease-1",
            VisionFallback.Budget(),
        )
        assertEquals(FrameRefusalKind.SENSITIVE_FIELD, (result as VisionFallback.Outcome.Refused).kind)
        assertTrue(asks.isEmpty())
    }

    @Test
    fun treeWithNodesIsNotAPictureCase() = runBlocking {
        val asks = mutableListOf<String>()
        val obs = observation()
        val result = fallback(asks).locate(
            view(obs),
            proven(obs),
            "Login",
            ScreenEvidence(treeComplete = false, treeNodes = 2, ocrLines = 0, wantedFoundByOcr = false),
            obs,
            "lease-1",
            VisionFallback.Budget(),
        )
        assertEquals(FrameRefusalKind.TREE_SUFFICIENT, (result as VisionFallback.Outcome.Refused).kind)
        assertTrue(asks.isEmpty())
    }

    @Test
    fun budgetStopsASecondLocateInTheSameStep() = runBlocking {
        val obs = observation()
        val budget = VisionFallback.Budget()
        val first = fallback().locate(
            view(obs), proven(obs), "Login", ScreenEvidence(false, 0, 0, false), obs, "lease-1", budget,
        )
        assertTrue(first is VisionFallback.Outcome.Found)
        assertEquals(2, budget.stepCalls)
        assertEquals(1, budget.runLocates)
        val second = fallback().locate(
            view(obs), proven(obs), "Login", ScreenEvidence(false, 0, 0, false), obs, "lease-1", budget,
        )
        assertEquals(FrameRefusalKind.BUDGET_EXHAUSTED, (second as VisionFallback.Outcome.Refused).kind)
    }
}
