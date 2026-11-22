package dev.pocketagent.agent.vision

import dev.pocketagent.agent.display.DisplayPlanningView
import dev.pocketagent.agent.display.OcrLineView
import dev.pocketagent.contracts.FrameSample
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationStamp
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M06a oracle: the bytes of a refused or stale frame never appear in any request body.
 *
 * The recording ask stands in for the HTTP layer: it keeps every image the provider would have received, so a canary
 * byte placed in the PNG proves absence at the closest point to the wire a unit test can reach.
 */
class VisionWireTest {

    private val canary = byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte())

    private fun observation() = Observation(
        taskId = "task-1",
        epoch = 1L,
        capturedAt = 1_000L,
        generation = 3,
        windows = listOf(Window(pkg = "dev.example", type = WindowType.APPLICATION, windowId = 7)),
        elements = emptyList(),
    )

    private fun view(obs: Observation) = DisplayPlanningView.fromText(
        stamp = ObservationStamp(obs.taskId, obs.epoch, obs.displayId, obs.incarnation, obs.generation, obs.contentVersion),
        packageName = "dev.example",
        windowId = 7,
        windowType = WindowType.APPLICATION,
        displayId = obs.displayId,
        lines = emptyList<OcrLineView>(),
    )

    private fun bound(obs: Observation, shareable: Boolean, refusal: FrameRefusalKind?, at: Long): FrameOutcome {
        val sample = FrameSample(
            png = canary + ByteArray(32) { 1 },
            width = 1080,
            height = 2400,
            shareable = shareable,
            reason = refusal?.let { FrameSample.FrameRefusal(it.name.lowercase()) },
        )
        return FrameOutcome.Proven(
            BoundFrame(
                sample = sample,
                stamp = ObservationStamp(obs.taskId, obs.epoch, obs.displayId, obs.incarnation, obs.generation, obs.contentVersion),
                leaseId = "lease-1",
                windowId = "7",
                capturedAtMs = at,
                geometry = FrameGeometry(1080, 2400),
                refusal = refusal,
            ),
        )
    }

    /** Every image a provider would have been sent, in call order. */
    private class Wire {
        val images = mutableListOf<ByteArray>()
        val prompts = mutableListOf<String>()
    }

    private fun fallback(wire: Wire, now: () -> Long = { 1_000L }) = VisionFallback(
        enabled = { true },
        now = now,
        size = { 1080 to 2400 },
        resolve = {
            VisionAccess.Resolution.Ready("fake/model", ask = { prompt, image ->
                wire.prompts += prompt
                wire.images += image
                if (prompt.contains("Yes or No")) "Yes" else """{"bbox":[100,200,300,400],"seen":"OK"}"""
            })
        },
        crop = { _, _ -> byteArrayOf(9) },
    )

    @Test
    fun refusedOrStaleFramesNeverReachHttpBody() = runBlocking {
        val obs = observation()
        val wire = Wire()

        // A sensitive page: the picture exists, may be read locally, may not leave.
        val refused = fallback(wire).locate(
            view(obs),
            bound(obs, shareable = false, refusal = FrameRefusalKind.SENSITIVE_FIELD, at = 1_000L),
            "Login",
            ScreenEvidence(false, 0, 0, false),
            obs,
            "lease-1",
            VisionFallback.Budget(),
        )
        assertTrue(refused is VisionFallback.Outcome.Refused)
        assertTrue("a refused frame makes no request at all", wire.images.isEmpty())

        // A proven-looking frame that is too old.
        val stale = fallback(wire, now = { 10_000L }).locate(
            view(obs),
            bound(obs, shareable = true, refusal = null, at = 1_000L),
            "Login",
            ScreenEvidence(false, 0, 0, false),
            obs,
            "lease-1",
            VisionFallback.Budget(),
        )
        assertTrue(stale is VisionFallback.Outcome.Refused)
        assertTrue("a stale frame makes no request at all", wire.images.isEmpty())

        // And the canary is in no recorded body (vacuous here, kept as the wire-level assertion).
        assertFalse(wire.images.any { image -> canary.all { it in image } })
    }
}
