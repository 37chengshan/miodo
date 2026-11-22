package dev.pocketagent.agent.display

import android.view.Surface
import dev.pocketagent.m0c.display.LiveVideoChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The video channel's safety rules: where a frame may be drawn, what a second window does, and what
 * a stop means. Decoding itself is platform work; these are the decisions around it.
 */
class LiveVideoChannelTest {

    private class FakeDecoder : LiveVideoChannel.VideoDecoder {
        var configureCalls = 0
        var releaseCalls = 0
        val fed = mutableListOf<Pair<Int, Boolean>>()
        /** Which frame was fed, by its first byte; lets a test tell the newest from the older ones. */
        val fedFirstBytes = mutableListOf<Byte>()
        /** Every configure/config call in order, for the M01b surface-prime test. */
        val calls = mutableListOf<String>()
        val configs = mutableListOf<ByteArray>()
        var accept = true
        var lastSurface: Surface? = null

        override fun configure(surface: Surface, width: Int, height: Int) {
            configureCalls++
            calls += "configure"
            lastSurface = surface
        }

        override fun config(bytes: ByteArray) {
            calls += "config"
            configs += bytes
        }

        override fun feed(bytes: ByteArray, presentationTimeUs: Long, keyFrame: Boolean): Boolean {
            if (!accept) return false
            fed += bytes.size to keyFrame
            fedFirstBytes += bytes.first()
            return true
        }

        override fun release() { releaseCalls++ }
    }

    /** A `Surface` cannot be constructed off-device; the channel only needs identity. */
    private fun surface(): Surface = Surface(android.graphics.SurfaceTexture(0))

    private fun channel(decoder: FakeDecoder, encoderFps: Int = 0) =
        LiveVideoChannel(1080, 2400, decoder, encoderFps = { encoderFps })

    @Test
    fun aFrameIsNeverDecodedWithoutASurface() {
        val decoder = FakeDecoder()
        val channel = channel(decoder)
        assertFalse("nowhere to draw yet", channel.offer(ByteArray(16), 0, keyFrame = true))
        assertTrue(decoder.fed.isEmpty())
        assertFalse(channel.drawing)
    }

    @Test
    fun attachingASurfaceConfiguresTheDecoderOnce() {
        val decoder = FakeDecoder()
        val channel = channel(decoder)
        val s = surface()
        channel.attach(s)
        channel.attach(s)
        assertEquals("attaching the same surface twice must not reconfigure", 1, decoder.configureCalls)
        assertTrue(channel.drawing)
        assertTrue(channel.offer(ByteArray(32), 1000, keyFrame = true))
        assertEquals(listOf(32 to true), decoder.fed)
    }

    @Test
    fun onlyTheNewestSurfaceIsFed() {
        val decoder = FakeDecoder()
        val channel = channel(decoder)
        val floating = surface()
        val fullscreen = surface()
        channel.attach(floating)
        channel.attach(fullscreen)
        // The decoder is reconfigured for the latest window; the older one is not painted into.
        assertEquals(2, decoder.configureCalls)
        assertTrue(decoder.lastSurface === fullscreen)
        // M01b: the first picture after an attach must be a key frame; a non-key one would be dropped by design.
        assertTrue(channel.offer(ByteArray(8), 2000, keyFrame = true))
        assertEquals(1, decoder.fed.size)
    }

    @Test
    fun detachingTheLiveSurfaceStopsPaintingIntoIt() {
        val decoder = FakeDecoder()
        val channel = channel(decoder)
        val s = surface()
        channel.attach(s)
        channel.detach(s)
        assertFalse("a detached window must not be drawn into", channel.drawing)
        assertFalse(channel.offer(ByteArray(8), 0, keyFrame = true))
        assertTrue("the decoder released its reference to the surface", decoder.releaseCalls >= 1)
        // Detaching a surface that was never attached is a no-op, not an error.
        channel.detach(surface())
    }

    @Test
    fun stopIsTerminalSoALateFrameCannotAppearAfterTheResult() {
        val decoder = FakeDecoder()
        val channel = channel(decoder)
        val live = surface()
        channel.attach(live)
        assertTrue(channel.offer(ByteArray(8), 0, keyFrame = true))
        channel.stop()
        assertTrue(channel.isStopped)
        assertFalse(channel.drawing)

        // Attaching the very same surface object back must not revive it: the "stopped" flag, not
        // just the cleared surface field, is what makes a late frame impossible.
        channel.attach(live)
        assertFalse("a stopped channel never draws again", channel.offer(ByteArray(8), 1, keyFrame = true))
        assertTrue("nothing may reach the decoder after stop", decoder.fed.size == 1)

        // A second stop is harmless (several shutdown paths can reach it).
        channel.stop()
    }

    @Test
    fun aSurfaceAttachedAfterStopIsIgnored() {
        val decoder = FakeDecoder()
        val channel = channel(decoder)
        channel.stop()
        channel.attach(surface())
        assertFalse("a stopped run must not start showing again", channel.drawing)
        assertEquals(0, decoder.configureCalls)
    }

    @Test
    fun theFrameRateNeverExceedsWhatTheEncoderReallyDoes() {
        val decoder = FakeDecoder()
        val channel = channel(decoder, encoderFps = 60)
        channel.setFps(120)
        assertEquals("the owner asked for 120, the encoder runs at 60", 60, channel.effectiveFps)
        channel.setFps(30)
        assertEquals(30, channel.effectiveFps)
        // No encoder reading yet: keep the owner's number rather than clamping to a guess.
        val unknown = channel(FakeDecoder())
        unknown.setFps(90)
        assertEquals(90, unknown.effectiveFps)
    }

    @Test
    fun aRejectedFrameIsNotCountedAsDrawn() {
        val decoder = FakeDecoder().apply { accept = false }
        val channel = channel(decoder)
        channel.attach(surface())
        assertFalse("the decoder refused it", channel.offer(ByteArray(8), 0, keyFrame = true))
        assertTrue(decoder.fed.isEmpty())
    }

    @Test
    fun anEmptyFrameIsIgnored() {
        val decoder = FakeDecoder()
        val channel = channel(decoder)
        channel.attach(surface())
        assertFalse(channel.offer(ByteArray(0), 0, keyFrame = true))
        assertTrue(decoder.fed.isEmpty())
    }

    // --- M12a: no feed after detach, latest-only, and the release budget ------------------------------------

    @Test
    fun detachedSurfaceHasNoFeed() {
        val decoder = FakeDecoder()
        val channel = channel(decoder)
        val live = surface()
        channel.attach(live)
        assertTrue(channel.offer(ByteArray(4) { 1 }, 0, keyFrame = true))
        assertEquals(1, decoder.fed.size)

        channel.detach(live)
        assertFalse("a detached window must never be fed again", channel.offer(ByteArray(4) { 2 }, 1, keyFrame = false))
        assertEquals("nor are frames held for a window that is gone", 0, channel.stats().pending)
        assertEquals(1, decoder.fed.size)

        // A window attached afterwards draws its own frames, never a frame from the detached one.
        val next = surface()
        channel.attach(next)
        assertTrue(channel.offer(ByteArray(4) { 3 }, 2, keyFrame = true))
        assertEquals(listOf(1.toByte(), 3.toByte()), decoder.fedFirstBytes)
    }

    @Test
    fun stopReleasesDecoderWithinBudget() {
        var now = 1_000L
        val decoder = FakeDecoder()
        val channel = LiveVideoChannel(1080, 2400, decoder, encoderFps = { 0 }, nowMillis = { now })
        val live = surface()
        channel.attach(live)
        assertTrue(channel.offer(ByteArray(4) { 4 }, 0, keyFrame = true))

        channel.stop()
        assertEquals("the codec is released exactly once", 1, decoder.releaseCalls)
        assertTrue(
            "the release must be within the two-second budget: ${channel.stats().releaseDelayMs}",
            channel.stats().releaseDelayMs in 0..2_000,
        )
        assertFalse("nothing is fed after stop", channel.offer(ByteArray(4) { 5 }, 1, keyFrame = false))
        // A late detach after stop is a no-op, not a second release.
        now += 5_000
        channel.detach(live)
        assertEquals(1, decoder.releaseCalls)
    }

    @Test
    fun onlyLatestFrameIsKept() {
        val decoder = FakeDecoder().apply { accept = false }
        val channel = channel(decoder)
        channel.attach(surface())

        // The decoder is not ready for three frames in a row: one slot, and the newest one wins. They are key frames
        // because M01b drops non-key pictures until the first key frame arrives; latest-only is about the frames that
        // are eligible at all.
        assertFalse(channel.offer(ByteArray(4) { 10 }, 0, keyFrame = true))
        assertFalse(channel.offer(ByteArray(4) { 11 }, 1, keyFrame = true))
        assertFalse(channel.offer(ByteArray(4) { 12 }, 2, keyFrame = true))

        val stats = channel.stats()
        assertEquals("one pending frame, not a queue", 1, stats.pending)
        assertEquals("the replaced frames were dropped", 2, stats.dropped)
        assertEquals("nothing reached the decoder yet", 0, stats.decoded)

        decoder.accept = true
        assertTrue("the newest frame is the one retried", channel.pump())
        assertEquals("the older frames are never fed later", listOf(12.toByte()), decoder.fedFirstBytes)
        assertEquals(1, channel.stats().decoded)
        assertEquals(0, channel.stats().pending)
    }

    // --- M01b: a new surface gets the parameter set, then waits for a key frame -----------------------------

    @Test
    fun newSurfaceGetsConfigThenWaitsForKeyFrame() {
        val decoder = FakeDecoder()
        var requested = 0
        val channel = LiveVideoChannel(
            1080, 2400, decoder,
            requestKeyFrame = { requested++ },
        )
        val config = byteArrayOf(7, 8, 9)

        val first = surface()
        channel.attach(first)
        assertEquals("an attach asks the helper for an I frame", 1, requested)
        channel.config(config)
        assertEquals("the config is handed to the running decoder", 1, decoder.configs.size)
        assertFalse(
            "a non-key picture is dropped until the requested key frame",
            channel.offer(byteArrayOf(1), 0, keyFrame = false),
        )
        assertEquals(0, decoder.fed.size)
        assertTrue(channel.offer(byteArrayOf(2), 1, keyFrame = true))
        assertEquals(listOf(2.toByte()), decoder.fedFirstBytes)
        // After the key frame, ordinary pictures flow again.
        assertTrue(channel.offer(byteArrayOf(3), 2, keyFrame = false))
        assertEquals(2, decoder.fed.size)

        // A new window: config goes in before configure, the helper is asked again, and non-key pictures wait.
        val second = surface()
        channel.attach(second)
        assertEquals("config precedes configure on a new surface", listOf("config", "configure"), decoder.calls.takeLast(2))
        assertEquals(2, decoder.configureCalls)
        assertEquals(2, decoder.configs.size)
        assertEquals(2, requested)
        assertFalse(channel.offer(byteArrayOf(4), 3, keyFrame = false))
        assertEquals(2, decoder.fed.size)
        assertTrue(channel.offer(byteArrayOf(5), 4, keyFrame = true))
        assertEquals(3, decoder.fed.size)
    }

    /** A decoder that is slow to configure and refuses a surface another codec already holds, like MediaCodec. */
    private class SlowExclusiveDecoder(private val configureMs: Long = 60) : LiveVideoChannel.VideoDecoder {
        private val inside = java.util.concurrent.atomic.AtomicInteger()
        val maxInside = java.util.concurrent.atomic.AtomicInteger()
        val configureCalls = java.util.concurrent.atomic.AtomicInteger()
        @Volatile var holder: Surface? = null

        override fun configure(surface: Surface, width: Int, height: Int) {
            configureCalls.incrementAndGet()
            val now = inside.incrementAndGet()
            maxInside.accumulateAndGet(now) { a, b -> maxOf(a, b) }
            try {
                if (holder === surface) throw IllegalArgumentException("already connected")
                Thread.sleep(configureMs)
                holder = surface
            } finally {
                inside.decrementAndGet()
            }
        }

        override fun feed(bytes: ByteArray, presentationTimeUs: Long, keyFrame: Boolean): Boolean = true

        override fun release() { holder = null }
    }

    @Test
    fun anAttachRacingTheStreamThreadConfiguresTheSurfaceOnce() {
        // 5560: attach (Main) and offer (stream thread) both saw "attached, not configured" and configured the same
        // surface; the second codec was refused with "already connected" and the exception killed the app.
        val decoder = SlowExclusiveDecoder()
        val channel = LiveVideoChannel(1080, 2400, decoder)
        val s = surface()
        val go = java.util.concurrent.CountDownLatch(1)
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val feeder = Thread {
            go.await()
            while (!stop.get()) channel.offer(ByteArray(8), 0, keyFrame = true)
        }.apply { start() }
        go.countDown()
        channel.attach(s)
        Thread.sleep(150)
        stop.set(true)
        feeder.join(2_000)
        assertEquals("one surface, one configure", 1, decoder.configureCalls.get())
        assertEquals("never two configures at once", 1, decoder.maxInside.get())
        assertTrue(channel.drawing)
    }

    @Test
    fun aDecoderThatRefusesTheSurfaceLeavesTheStillFrameInsteadOfThrowing() {
        val decoder = object : LiveVideoChannel.VideoDecoder {
            var configureCalls = 0
            var releaseCalls = 0
            override fun configure(surface: Surface, width: Int, height: Int) {
                configureCalls++
                throw IllegalArgumentException("already connected")
            }
            override fun feed(bytes: ByteArray, presentationTimeUs: Long, keyFrame: Boolean): Boolean = true
            override fun release() { releaseCalls++ }
        }
        val channel = LiveVideoChannel(1080, 2400, decoder)
        val s = surface()
        channel.attach(s) // must not throw: on Main this is the app
        repeat(5) { assertFalse(channel.offer(ByteArray(8), 0, keyFrame = true)) }
        assertEquals("a refused surface is not retried on every frame", 1, decoder.configureCalls)
        assertTrue("the half-configured codec is released", decoder.releaseCalls >= 1)
        channel.attach(surface())
        assertEquals("a new window gets a fresh try", 2, decoder.configureCalls)
    }
}
