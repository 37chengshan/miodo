package dev.pocketagent.appui.live

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import dev.pocketagent.agent.LiveFrame
import dev.pocketagent.agent.display.LiveFrameDecoder
import dev.pocketagent.agent.display.LiveFramePublisher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream

/**
 * M01c: the still picture that makes the live window exist, and the three rules a picture of a phone needs.
 *
 * The wiring is [LiveFramePublisher]; the session part is pinned separately. Bitmaps need Android, so this lives in
 * appui's Robolectric tests rather than the agent module's host tests (same pattern as the mascot frame cache).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EngineLiveFrameTest {

    /** A frame with two shades, as a real screen has: a flat capture is refused as blank by the publisher (U19). */
    private fun bitmap(w: Int, h: Int): Bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
        setPixels(IntArray(w * h) { if ((it / w) % 2 == 0) 0xFF202020.toInt() else 0xFFE0E0E0.toInt() }, 0, w, 0, 0, w, h)
    }

    /** A PNG of [w]×[h] with two shades, so the codec has real content to sample. */
    private fun png(w: Int, h: Int): ByteArray {
        val b = bitmap(w, h)
        val pixels = IntArray(w * h) { if ((it / w) % 2 == 0) 0xFF202020.toInt() else 0xFFE0E0E0.toInt() }
        b.setPixels(pixels, 0, w, 0, 0, w, h)
        val out = ByteArrayOutputStream()
        b.compress(Bitmap.CompressFormat.PNG, 100, out)
        b.recycle()
        return out.toByteArray()
    }

    private fun collector() = mutableListOf<LiveFrame?>()

    @Test
    fun stepCapturePublishesFrame() {
        val frames = collector()
        var decodes = 0
        val publisher = LiveFramePublisher(
            publish = { frames += it },
            isLive = { it == "run-1" },
            decode = { _, _ -> decodes++; bitmap(4, 4) },
        )
        publisher.begin("run-1", virtual = true, displayWidth = 1080, displayHeight = 2400)
        // The tap executed before this picture is attached to it as a screen fraction.
        publisher.recordTap("run-1", 540, 1200)
        assertTrue(publisher.publishStep("run-1", byteArrayOf(1, 2, 3), shareable = true, displayId = 7))

        val frame = frames.single { it != null }!!
        assertEquals("the UI keys on a growing sequence", 1L, frame.seq)
        assertEquals(7, frame.displayId)
        assertEquals(0.5f, frame.tap!!.x)
        assertEquals(0.5f, frame.tap!!.y)
        assertEquals("one decode for one published frame", 1, decodes)
    }

    @Test
    fun firstFrameArrivesBeforeFirstStep() {
        // The session captures the just-created display before the loop runs (source order pinned below); the
        // publisher therefore gets its first picture with no tap and sequence 1, without waiting for any step.
        val frames = collector()
        val publisher = LiveFramePublisher(
            publish = { frames += it },
            isLive = { it == "run-1" },
            decode = { _, _ -> bitmap(4, 4) },
        )
        publisher.begin("run-1", virtual = true, displayWidth = 1080, displayHeight = 2400)
        assertTrue(publisher.publishStep("run-1", byteArrayOf(1), shareable = true, displayId = 7))
        val first = frames.single { it != null }!!
        assertEquals(1L, first.seq)
        assertNull("no action has run yet, so no ring", first.tap)

        // Source: the first capture is taken before the loop begins, so it cannot be "after step one".
        val session = java.io.File("../agent/src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
        val firstCapture = session.indexOf("captureTaskFrameAny(")
        val loopRuns = session.indexOf("run.run(userText)")
        assertTrue("the session must take a first frame", firstCapture >= 0)
        assertTrue("the loop must still run", loopRuns >= 0)
        assertTrue("the first frame is captured before the loop starts", firstCapture < loopRuns)
    }

    @Test
    fun runEndKeepsTheLastFrameForTheCardAndTheNextRunClearsIt() {
        val frames = collector()
        val publisher = LiveFramePublisher(
            publish = { frames += it },
            isLive = { it == "run-1" },
            decode = { _, _ -> bitmap(4, 4) },
        )
        publisher.begin("run-1", virtual = true, displayWidth = 1080, displayHeight = 2400)
        publisher.publishStep("run-1", byteArrayOf(1), shareable = true, displayId = 7)
        assertNotNull(frames.last())

        // U19 (12-02): the ended card shows the last frame the run saw, so ending keeps it; the next run clears it.
        publisher.end("run-1")
        assertNotNull("the ended card keeps the last frame", publisher.current)
        assertNotNull("and the UI is not told to drop it", frames.last())
        publisher.begin("run-2", virtual = true, displayWidth = 1080, displayHeight = 2400)
        assertNull("a new run takes the old picture off the screen", frames.last())
        assertNull(publisher.current)

        // Source: both the loop's finally and the owner's Stop end the still, not just the stream.
        val session = java.io.File("../agent/src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
        val finallyAt = session.indexOf("} finally {", session.indexOf("loopJob = scope.launch(loopDispatcher)"))
        assertTrue("the finally ends the still", "liveFrames.end(runId)" in session.substring(finallyAt, finallyAt + 1_200))
        val stop = session.substringAfter("override fun stop()").take(2_500)
        assertTrue("Stop ends the still immediately", "liveFrames.end(runId)" in stop)
    }

    /** U19 (12-02): the black frame of a display in transition must not become the card's picture. */
    @Test
    fun aBlankCaptureNeverReplacesTheFrame() {
        val frames = collector()
        var blank = false
        val publisher = LiveFramePublisher(
            publish = { frames += it },
            isLive = { it == "run-1" },
            decode = { _, _ -> if (blank) Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888) else bitmap(64, 64) },
        )
        publisher.begin("run-1", virtual = true, displayWidth = 1080, displayHeight = 2400)
        assertTrue(publisher.publishStep("run-1", byteArrayOf(1), shareable = true, displayId = 7))
        assertNotNull(frames.singleOrNull { it != null })
        blank = true
        assertFalse("a display drawing nothing is not published", publisher.publishStep("run-1", byteArrayOf(2), shareable = true, displayId = 7))
        assertNotNull("the last real frame stays", publisher.current)
    }

    @Test
    fun protectedOrSensitivePageIsNeverPublished() {
        val frames = collector()
        var decodes = 0
        val publisher = LiveFramePublisher(
            publish = { frames += it },
            isLive = { it == "run-1" },
            decode = { _, _ -> decodes++; bitmap(4, 4) },
        )
        publisher.begin("run-1", virtual = true, displayWidth = 1080, displayHeight = 2400)
        publisher.publishStep("run-1", byteArrayOf(1), shareable = true, displayId = 7)
        val publishedBefore = frames.count { it != null }

        // The capture path's verdict says this page must not be shown: no decode, and the old picture is cleared.
        assertFalse(publisher.publishStep("run-1", byteArrayOf(2), shareable = false, displayId = 7))
        assertEquals("a refused frame must not be decoded for display", 1, decodes)
        assertEquals("and no new picture was published", publishedBefore, frames.count { it != null })
        assertNull("the previous screen is cleared", frames.last())
    }

    @Test
    fun staleRunFrameIsNeverPublished() {
        val frames = collector()
        var live = "run-1"
        val publisher = LiveFramePublisher(
            publish = { frames += it },
            isLive = { it == live },
            decode = { _, _ -> bitmap(4, 4) },
        )
        publisher.begin("run-1", virtual = true, displayWidth = 1080, displayHeight = 2400)
        publisher.publishStep("run-1", byteArrayOf(1), shareable = true, displayId = 7)
        publisher.begin("run-2", virtual = true, displayWidth = 1080, displayHeight = 2400)
        live = "run-2"

        // A capture from the old run finishing after the new one began must be dropped.
        assertFalse("the old run may not publish into the new task's window", publisher.publishStep("run-1", byteArrayOf(2), shareable = true, displayId = 7))
        assertEquals("and the new run's window shows no old picture", null, frames.last())

        assertTrue(publisher.publishStep("run-2", byteArrayOf(3), shareable = true, displayId = 7))
        assertNotNull(frames.last())
    }

    @Test
    fun mainScreenRunPublishesNothing() {
        val frames = collector()
        val publisher = LiveFramePublisher(
            publish = { frames += it },
            isLive = { it == "run-1" },
            decode = { _, _ -> bitmap(4, 4) },
        )
        publisher.begin("run-1", virtual = false, displayWidth = 1080, displayHeight = 2400)
        assertFalse(publisher.publishStep("run-1", byteArrayOf(1), shareable = true, displayId = 0))
        assertTrue("a main-screen run never mirrors the owner's display", frames.isEmpty())
    }

    @Test
    fun frameIsDownscaledTo720() {
        val source = png(1080, 2400)
        val decoded = LiveFrameDecoder.decode(source, maxSide = 720)
        assertNotNull("the synthetic screenshot must decode", decoded)
        try {
            val longest = maxOf(decoded!!.width, decoded.height)
            assertTrue("the long side must be capped: $longest", longest <= 720)
            assertEquals("and use the cap, not a much smaller sample", 720, longest)
            // 1080×2400 is exactly 9:20, and the scale keeps it.
            assertEquals(9f / 20f, decoded.width.toFloat() / decoded.height, 0.02f)
        } finally {
            decoded?.recycle()
        }
    }

    @Test
    fun engineWiresFramesOnlyForVirtualRuns() {
        // The session-level half: a virtual display starts the frame owner and takes the first picture; the OCR
        // capture feeds later ones; a main-screen run has no sink at all.
        val session = java.io.File("../agent/src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
        assertTrue("the run begins the frame owner", "liveFrames.begin(" in session)
        assertTrue("with the virtual fact", "virtual = screen.lease != null" in session)
        assertTrue("the first still", "captureTaskFrameAny(" in session)
        assertTrue("the step capture seam", "onSample = if (screen.lease != null)" in session)
        assertTrue("the tap hook", "liveFrames.recordTap(" in session)
        assertTrue("take-over clears it", "liveFrames.clear(" in session)
        assertTrue("the protection hook clears it", "progress.reason == WaitReason.ProtectedWindow" in session)
        assertTrue("Stop/close/reset end it", "liveFrames.end(runId)" in session)
    }

    /** U18: solid/blank virtual-display launcher screens (even with a thin status bar) are rejected. */
    @Test
    fun blankSolidScreenIsRejectedByDecoderAndPublisher() {
        val blank = bitmap(360, 800)
        val pixels = IntArray(360 * 800) { 0xFFEAEBF2.toInt() }
        // Add a dark status-bar sliver at the top edge: the body is still completely blank.
        for (i in 0 until 360 * 24) pixels[i] = 0xFF1F2229.toInt()
        blank.setPixels(pixels, 0, 360, 0, 0, 360, 800)
        assertTrue("blank pale launcher frame must be detected", LiveFrameDecoder.isBlankScreen(blank))

        val out = ByteArrayOutputStream()
        blank.compress(Bitmap.CompressFormat.PNG, 100, out)
        blank.recycle()

        val frames = collector()
        val publisher = LiveFramePublisher(publish = { frames += it }, isLive = { it == "run-1" })
        publisher.begin("run-1", virtual = true, displayWidth = 1080, displayHeight = 2400)
        assertFalse("blank screen must not be published to the live window", publisher.publishStep("run-1", out.toByteArray(), shareable = true, displayId = 7))
        assertTrue("UI received no blank frame", frames.isEmpty())
        assertNull(publisher.current)
    }

    /** U18: real app screens publish normally, and a later blank transition never overwrites a good frame. */
    @Test
    fun realAppScreenPublishesAndBlankTransitionDoesNotOverwriteIt() {
        val real = bitmap(360, 800)
        val pixels = IntArray(360 * 800) { idx ->
            val y = idx / 360
            val x = idx % 360
            when {
                y in 120..220 && x in 32..328 -> 0xFF1A1D24.toInt()
                y in 260..340 && x in 32..240 -> 0xFF07C160.toInt()
                else -> 0xFFF7F8FA.toInt()
            }
        }
        real.setPixels(pixels, 0, 360, 0, 0, 360, 800)
        assertFalse("real UI content must not be flagged blank", LiveFrameDecoder.isBlankScreen(real))
        val realOut = ByteArrayOutputStream()
        real.compress(Bitmap.CompressFormat.PNG, 100, realOut)
        real.recycle()

        val blank = bitmap(360, 800)
        blank.eraseColor(0xFFEAEBF2.toInt())
        val blankOut = ByteArrayOutputStream()
        blank.compress(Bitmap.CompressFormat.PNG, 100, blankOut)
        blank.recycle()

        val frames = collector()
        val publisher = LiveFramePublisher(publish = { frames += it }, isLive = { it == "run-1" })
        publisher.begin("run-1", virtual = true, displayWidth = 1080, displayHeight = 2400)
        assertTrue(publisher.publishStep("run-1", realOut.toByteArray(), shareable = true, displayId = 7))
        val good = publisher.current
        assertNotNull(good)
        assertFalse(publisher.publishStep("run-1", blankOut.toByteArray(), shareable = true, displayId = 7))
        assertEquals("the last real frame stays intact", good!!.seq, publisher.current!!.seq)
    }
}
