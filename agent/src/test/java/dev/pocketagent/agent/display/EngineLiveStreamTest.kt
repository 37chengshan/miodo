package dev.pocketagent.agent.display

import android.view.Surface
import dev.pocketagent.agent.LiveStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M01b: the live stream belongs to the run that is live, and a failed start publishes nothing.
 *
 * The socket, reader and decoder are production resources; the question "may this run's picture be shown at all"
 * is pure, so it lives in [LiveStreamWiring] and is tested with a fake stream. The last test pins that
 * `EngineSession` actually goes through it (and never around it) — the failure this task exists to fix was a flow
 * that was exposed but never fed.
 */
class EngineLiveStreamTest {

    private class FakeStream(private val label: String) : LiveStream {
        override val width: Int = 1080
        override val height: Int = 2400
        var reportedFps: Int = 0
        override fun attach(surface: Surface) {}
        override fun detach(surface: Surface) {}
        override fun setFps(fps: Int) { reportedFps = fps }
        override fun toString(): String = label
    }

    @Test
    fun virtualRunPublishesStreamAndEndClearsIt() {
        val published = mutableListOf<LiveStream?>()
        val live = mutableSetOf("run-1")
        val wiring = LiveStreamWiring(
            publish = { stream -> published += stream },
            isLive = { runId -> runId in live },
        )
        wiring.begin("run-1")
        val stream = wiring.startFor("run-1") { FakeStream("one") }

        assertNotNull("a live virtual run must get its stream", stream)
        assertEquals("the UI receives the stream", listOf<LiveStream?>(stream), published)

        wiring.end("run-1")
        assertEquals("the run ending clears the picture", listOf<LiveStream?>(stream, null), published)
        assertNull(wiring.current)
    }

    @Test
    fun staleRunStreamIsNeverPublished() {
        val published = mutableListOf<LiveStream?>()
        val live = mutableSetOf("run-1")
        val wiring = LiveStreamWiring(
            publish = { stream -> published += stream },
            isLive = { runId -> runId in live },
        )
        wiring.begin("run-1")
        wiring.begin("run-2")
        live += "run-2"

        // The old run's socket finished opening after the new run began: it must not publish.
        assertNull("a stale run may never publish over a new one", wiring.startFor("run-1") { FakeStream("one") })
        assertTrue("and the UI saw nothing from it", published.isEmpty())

        val second = wiring.startFor("run-2") { FakeStream("two") }
        assertNotNull("the new run's own stream is published", second)
        assertEquals(listOf<LiveStream?>(second), published)
    }

    @Test
    fun streamFailureKeepsStillFrames() {
        val published = mutableListOf<LiveStream?>()
        val wiring = LiveStreamWiring(
            publish = { stream -> published += stream },
            isLive = { it == "run-1" },
        )
        wiring.begin("run-1")

        // The helper refused the encoder (or the socket would not connect): null is the whole failure verdict.
        assertNull(wiring.startFor("run-1") { null })
        assertEquals("a failed stream must not be presented as a live picture", emptyList<LiveStream?>(), published)
        assertNull("so the UI stays on its still-frame path", wiring.current)

        // The run is still alive; a later attempt may succeed, which is the only moment a stream appears.
        val ok = wiring.startFor("run-1") { FakeStream("late") }
        assertNotNull(ok)
        assertEquals(listOf<LiveStream?>(ok), published)
    }

    @Test
    fun engineWiresTheStreamToTheLiveRunOnly() {
        // The code that was missing before M01b: a production start, a production decoder, and a publication owned by
        // the run gate. Without these, liveStream stayed null forever (the UI showed only the step still).
        val session = java.io.File("src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
        assertTrue("start is wired after the display exists", "startLiveStream(runId, screen.lease, service)" in session)
        assertTrue("a real reader", "LiveStreamReader(" in session)
        assertTrue("a real decoder", "MediaCodecVideoDecoder()" in session)
        assertTrue("the UI adapter", "DeviceLiveStream(" in session)
        assertTrue("publication goes through the run-owned gate", "liveStreamGate.startFor(runId" in session)
        assertTrue("the loop's finally stops the stream", "stopLiveStream(runId)" in session)
        assertTrue("the owner's Stop clears it off Main", "streamWork.launch { closeLiveStreamResources(runId) }" in session)
        assertTrue("a protected screen stops it", "progress.reason == WaitReason.ProtectedWindow" in session)
        assertFalse("no unguarded publisher may exist", "fun publishStream(" in session)
    }
}
