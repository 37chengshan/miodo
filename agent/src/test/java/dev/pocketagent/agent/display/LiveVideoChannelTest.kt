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
        var accept = true
        var lastSurface: Surface? = null

        override fun configure(surface: Surface, width: Int, height: Int) {
            configureCalls++
            lastSurface = surface
        }

        override fun feed(bytes: ByteArray, presentationTimeUs: Long, keyFrame: Boolean): Boolean {
            if (!accept) return false
            fed += bytes.size to keyFrame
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
        assertTrue(channel.offer(ByteArray(8), 2000, keyFrame = false))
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
}
