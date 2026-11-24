package dev.pocketagent.agent.vision

import dev.pocketagent.agent.display.TextScreenFallback
import dev.pocketagent.agent.display.FrameFacts
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.m0c.display.OcrLine
import dev.pocketagent.m0c.display.ScreenOcr
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M06a oracle: a failed capture is a typed refusal, never the previous frame.
 *
 * The mutation this exists for is the one the W1e prototype had: keeping `lastFrame` and handing it back when the
 * next capture fails. That answers "what was on the screen" with a screen the run may have already left.
 */
class FrameBindingTest {

    private object EmptyOcr : ScreenOcr {
        override suspend fun read(png: ByteArray): List<OcrLine> = emptyList()
    }

    private fun observation(windows: List<Window> = listOf(Window("dev.example", WindowType.APPLICATION, windowId = 7))) =
        Observation(
            taskId = "task-1",
            epoch = 1L,
            capturedAt = 1_000L,
            generation = 3,
            windows = windows,
            elements = emptyList(),
        )

    @Test
    fun captureFailureIsTypedAndNeverReusesThePreviousFrame() = runBlocking {
        var capture: ByteArray? = byteArrayOf(0x41)
        val fallback = TextScreenFallback(
            captureFrame = { capture?.let { dev.pocketagent.m0c.display.CapturedFrame(it, 0, 0, 0) } },
            ocr = EmptyOcr,
            size = { 1080 to 2400 },
            frameFacts = { FrameFacts(singleColour = false, nonBlackPermille = 300) },
        )
        val obs = observation()
        val first = fallback.bound(obs, 0, "lease-1", 1_000L)
        assertTrue(first is FrameOutcome.Proven)
        assertEquals(0x41.toByte(), (first as FrameOutcome.Proven).frame.sample.png[0])

        capture = null
        val second = fallback.bound(obs, 0, "lease-1", 1_001L)
        assertTrue("the next screen's capture failed: that is an answer", second is FrameOutcome.Refused)
        assertEquals(FrameRefusalKind.NO_CAPTURE, (second as FrameOutcome.Refused).kind)
    }

    @Test
    fun sensitivePageIsBoundLocallyButNotShareable() = runBlocking {
        val fallback = TextScreenFallback(
            captureFrame = { dev.pocketagent.m0c.display.CapturedFrame(byteArrayOf(0x41), 0, 0, 0) },
            ocr = EmptyOcr,
            size = { 1080 to 2400 },
            frameFacts = { FrameFacts(singleColour = false, nonBlackPermille = 300) },
        )
        val obs = observation().copy(elements = listOf(sensitiveElement()))
        val outcome = fallback.bound(obs, 0, "lease-1", 1_000L)
        val frame = (outcome as FrameOutcome.Proven).frame
        assertFalse("a sensitive page may be read locally", frame.shareable)
        assertEquals(FrameRefusalKind.SENSITIVE_FIELD, frame.refusal)
    }

    @Test
    fun noApplicationWindowIsUnattributableAndNotShareable() = runBlocking {
        val fallback = TextScreenFallback(
            captureFrame = { dev.pocketagent.m0c.display.CapturedFrame(byteArrayOf(0x41), 0, 0, 0) },
            ocr = EmptyOcr,
            size = { 1080 to 2400 },
            frameFacts = { FrameFacts(singleColour = false, nonBlackPermille = 300) },
        )
        val outcome = fallback.bound(observation(windows = emptyList()), 0, "lease-1", 1_000L)
        val frame = (outcome as FrameOutcome.Proven).frame
        assertFalse("no application window means no owner to share it for", frame.shareable)
        assertEquals(FrameRefusalKind.NO_APPLICATION_WINDOW, frame.refusal)
        assertEquals(null, frame.windowId)
    }

    private fun sensitiveElement() = dev.pocketagent.contracts.Element(
        ref = "e1",
        role = dev.pocketagent.contracts.ElementRole.EDIT_TEXT,
        label = "Password",
        sensitiveField = true,
        pkg = "dev.example",
        windowId = 7,
        bounds = dev.pocketagent.contracts.Bounds(0, 0, 100, 100),
    )
}
