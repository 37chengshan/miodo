package dev.pocketagent.agent.vision

import dev.pocketagent.agent.display.DisplayPlanningView
import dev.pocketagent.agent.display.OcrLineView
import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.FrameSample
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.ObservationStamp
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M06a oracle: a stop between the locating look and the confirmation skips the second request, and a vision
 * candidate can never confirm a send/payment/credential action.
 */
class SightTapTest {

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

    private fun proven(obs: Observation) = FrameOutcome.Proven(
        BoundFrame(
            sample = FrameSample(byteArrayOf(1), 1080, 2400, shareable = true),
            stamp = ObservationStamp(obs.taskId, obs.epoch, obs.displayId, obs.incarnation, obs.generation, obs.contentVersion),
            leaseId = "lease-1",
            windowId = "7",
            capturedAtMs = 1_000L,
            geometry = FrameGeometry(1080, 2400),
        ),
    )

    @Test
    fun cancelBetweenImageAndZoomSkipsSecondRequest() = runBlocking {
        var asked = 0
        val fallback = VisionFallback(
            enabled = { true },
            now = { 1_000L },
            size = { 1080 to 2400 },
            resolve = {
                VisionAccess.Resolution.Ready("fake/model", ask = { prompt, _ ->
                    asked++
                    if (prompt.contains("Yes or No")) "Yes" else """{"bbox":[100,200,300,400],"seen":"OK"}"""
                })
            },
            crop = { _, _ -> byteArrayOf(9) },
        )
        val obs = observation()
        val result = fallback.locate(
            view(obs),
            proven(obs),
            "Login",
            ScreenEvidence(false, 0, 0, false),
            obs,
            "lease-1",
            VisionFallback.Budget(),
            // False before the first request, true as soon as it has returned: the stop lands between the two.
            cancelled = { asked > 0 },
        )
        assertEquals(1, asked)
        assertEquals(
            FrameRefusalKind.CANCELLED,
            (result as VisionFallback.Outcome.Refused).kind,
        )
    }

    @Test
    fun visionCandidateNeverConfirmsSend() {
        val candidate = VisionFallback.Outcome.Found(
            point = VisionFallback.Point(10, 20),
            box = VisionLocator.Box(0, 0, 20, 40),
            confirmed = true,
            unverified = false,
        )
        assertTrue("a located point may become a tap", VisionConfirm.mayAuthorise(ActionParams.TapAt(10, 20)))
        assertFalse("never a send", VisionConfirm.mayAuthorise(ActionParams.EditorAction("send")))
        assertFalse("never typed credentials", VisionConfirm.mayAuthorise(ActionParams.SetText("hunter2")))
        assertTrue("a send keeps its owner approval", VisionConfirm.needsOwner(ActionParams.EditorAction("send")))
        assertEquals(ActionParams.TapAt(10, 20), VisionConfirm.tapFor(candidate))
        assertEquals(
            "an unconfirmed candidate produces no action",
            null,
            VisionConfirm.tapFor(candidate.copy(confirmed = false)),
        )
    }

    @Test
    fun aWindowCandidateBecomesAPointInsideItsDialog() {
        // J1: a dialog at (60,800), 960x700, photographed at its own size. A candidate at its centre (480,330) is at
        // (540,1130) on screen — inside the dialog's rectangle 60..1020 x 800..1500. The old display-scaled formula
        // produced (600,1931), which is BELOW the dialog: the tap would have landed on whatever is under it.
        val geometry = FrameGeometry(
            width = 960, height = 700,
            sourceWidth = 960, sourceHeight = 700,
            originX = 60, originY = 800,
        )
        val found = VisionFallback.Outcome.Found(
            point = VisionFallback.Point(480, 330),
            box = VisionLocator.Box(400, 300, 560, 360),
            confirmed = true,
            unverified = false,
            geometry = geometry,
        )
        val tap = VisionConfirm.tapFor(found, found.geometry)
        assertEquals("origin applied, no display scaling", ActionParams.TapAt(540, 1130), tap)
        assertTrue("the tap is inside the dialog", geometry.isInsideSource(540, 1130))
    }

    @Test
    fun aHalfSizePictureIsScaledUpToTheWindow() {
        // A picture at half the window's size: (240,165) must become the same (540,1130).
        val geometry = FrameGeometry(
            width = 480, height = 350,
            sourceWidth = 960, sourceHeight = 700,
            originX = 60, originY = 800,
        )
        val found = VisionFallback.Outcome.Found(
            point = VisionFallback.Point(240, 165),
            box = VisionLocator.Box(200, 150, 280, 180),
            confirmed = true,
            unverified = false,
            geometry = geometry,
        )
        assertEquals(ActionParams.TapAt(540, 1130), VisionConfirm.tapFor(found, found.geometry))
    }

    @Test
    fun aCandidateOutsideThePictureIsNotTapped() {
        // Only "on the display" was checked before; a point outside the picture was still turned into a tap.
        val geometry = FrameGeometry(
            width = 960, height = 700,
            sourceWidth = 960, sourceHeight = 700,
            originX = 60, originY = 800,
        )
        val outside = VisionFallback.Outcome.Found(
            point = VisionFallback.Point(960, 330),
            box = VisionLocator.Box(900, 300, 1000, 360),
            confirmed = true,
            unverified = false,
            geometry = geometry,
        )
        assertNull("no tap for a point that is not in the picture", VisionConfirm.tapFor(outside, outside.geometry))
    }

    @Test
    fun aPictureThatCannotBeMappedProducesNoTap() {
        // A geometry with no pixels is not "the screen": guessing would tap wherever the raw point happened to be.
        val found = VisionFallback.Outcome.Found(
            point = VisionFallback.Point(480, 330),
            box = VisionLocator.Box(400, 300, 560, 360),
            confirmed = true,
            unverified = false,
            geometry = FrameGeometry(0, 0),
        )
        assertNull("no mapping, no tap", VisionConfirm.tapFor(found, found.geometry))
    }
}
