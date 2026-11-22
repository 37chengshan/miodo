package dev.pocketagent.agent.display

import dev.pocketagent.m0c.display.HelperProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The app↔helper line protocol.
 *
 * A wrong reply must never be read as success: the helper is the only thing that can say a display
 * exists, so an unknown line has to fail closed.
 */
class HelperProtocolTest {

    @Test
    fun aDisplayIdIsOnlyAcceptedWhenTheLineIsWellFormed() {
        assertEquals(HelperProtocol.Reply.Ready(4), HelperProtocol.parse("OK display=4 size=1080x2400"))
        assertEquals(HelperProtocol.Reply.Ready(12), HelperProtocol.parse("  OK display=12 size=1x1  \n"))
        // Display 0 is the phone's own screen: a helper that reports it did not create anything.
        assertTrue(HelperProtocol.parse("OK display=0 size=1080x2400") is HelperProtocol.Reply.Failed)
        assertTrue(HelperProtocol.parse("OK display=x size=1080x2400") is HelperProtocol.Reply.Failed)
    }

    @Test
    fun aStartupNoteIsItsOwnKindOfLine() {
        // Notes are status, not answers. If a reader confuses them, a helper that reports its flags is
        // reported as unsupported (that happened in a device run).
        assertEquals(
            HelperProtocol.Reply.Note("destroy_content_on_removal=1 flags=65793"),
            HelperProtocol.parse("NOTE destroy_content_on_removal=1 flags=65793"),
        )
        assertTrue(HelperProtocol.parse("NOTE") is HelperProtocol.Reply.Unexpected)
    }

    @Test
    fun theStreamReplyCarriesAUsableLoopbackPort() {
        val reply = HelperProtocol.parse("STREAMING 41234 fps=60")
        assertEquals(HelperProtocol.Reply.Streaming(41234, 60), reply)
        assertTrue(HelperProtocol.parse("STREAMING 0 fps=60") is HelperProtocol.Reply.Failed)
        assertTrue(HelperProtocol.parse("STREAMING 99999 fps=60") is HelperProtocol.Reply.Failed)
        // Port missing entirely must not silently become "any port".
        assertTrue(HelperProtocol.parse("STREAMING fps=60") is HelperProtocol.Reply.Failed)
    }

    @Test
    fun framesAndFpsChangesAreParsed() {
        assertEquals(
            HelperProtocol.Reply.Frame("/data/local/tmp/pa-frame.png", 1080, 2400),
            HelperProtocol.parse("FRAME /data/local/tmp/pa-frame.png 1080x2400"),
        )
        assertTrue(HelperProtocol.parse("FRAME 1080x2400") is HelperProtocol.Reply.Failed)
        assertEquals(HelperProtocol.Reply.FpsChanged(30), HelperProtocol.parse("FPS 30"))
        assertTrue(HelperProtocol.parse("FPS fast") is HelperProtocol.Reply.Failed)
        assertEquals(HelperProtocol.Reply.NoFrame, HelperProtocol.parse("NOFRAME"))
        assertEquals(HelperProtocol.Reply.KeyFrame, HelperProtocol.parse("KEYFRAME"))
        assertEquals(HelperProtocol.Reply.Stopped("RELEASED"), HelperProtocol.parse("RELEASED"))
        assertEquals(HelperProtocol.Reply.Stopped("STREAMSTOPPED"), HelperProtocol.parse("STREAMSTOPPED"))
    }

    @Test
    fun streamstopIsNotParsedAsStream() {
        // M01b: the helper is a Java process, so this is the equivalent of driving its dispatch. `stream` is
        // matched before `streamstop` in a buggy build, and `startsWith("stream")` turns "streamstop" into a start
        // attempt with port "stop" — the video then never stops. The stop branch must be checked first, and the
        // start branch must match the command exactly (or with a port), never any word starting with "stream".
        val helper = java.io.File("../m0c-lib/src/main/helper/com/pocketagent/helper/Main.java").readText()
        val stopBranch = helper.indexOf("line.startsWith(\"streamstop\")")
        val startBranch = helper.indexOf("line.equals(\"stream\") || line.startsWith(\"stream \")")
        assertTrue("the helper must have a streamstop branch", stopBranch > 0)
        assertTrue("and a stream branch that matches only the command/port", startBranch > 0)
        assertTrue("streamstop must be dispatched before stream", stopBranch < startBranch)
    }

    @Test
    fun anUnknownOrOversizedReplyIsNeverTreatedAsSuccess() {
        // A helper that answers something we do not know has not proved what we asked.
        assertTrue(HelperProtocol.parse("SOMETHING NEW") is HelperProtocol.Reply.Unexpected)
        assertTrue(HelperProtocol.parse("") is HelperProtocol.Reply.Unexpected)
        val huge = "OK display=" + "1".repeat(HelperProtocol.MAX_LINE_CHARS)
        assertTrue(HelperProtocol.parse(huge) is HelperProtocol.Reply.Failed)
    }

    @Test
    fun frameHeadersAreValidatedBeforeAnythingIsAllocated() {
        fun header(flags: Int, length: Int, pts: Long): ByteArray {
            val out = ByteArray(HelperProtocol.FRAME_HEADER_BYTES + 2)
            out[0] = flags.toByte()
            out[1] = (length shr 24).toByte()
            out[2] = (length shr 16).toByte()
            out[3] = (length shr 8).toByte()
            out[4] = length.toByte()
            for (i in 0 until 8) out[5 + i] = (pts shr (8 * (7 - i))).toByte()
            return out
        }

        val parsed = HelperProtocol.readHeader(header(HelperProtocol.FRAME_FLAG_KEY or HelperProtocol.FRAME_FLAG_CONFIG, 1024, 123456L))
        assertNotNull(parsed)
        assertEquals(1024, parsed!!.payloadLength)
        assertEquals(123456L, parsed.ptsUs)
        assertTrue(HelperProtocol.isKeyFrame(parsed.flags))
        assertTrue(HelperProtocol.isConfigFrame(parsed.flags))

        // A truncation, a zero length and an absurd length are all "no frame", never "empty frame".
        assertNull(HelperProtocol.readHeader(ByteArray(5)))
        assertNull(HelperProtocol.readHeader(header(0, 0, 0)))
        assertNull(HelperProtocol.readHeader(header(0, HelperProtocol.MAX_FRAME_BYTES + 1, 0)))
        assertNull(HelperProtocol.readHeader(header(0, -1, 0)))
    }

    @Test
    fun theEffectiveFrameRateIsTheSlowestOfOwnerPanelAndEncoder() {
        assertEquals(60, HelperProtocol.effectiveFps(60, 60f, 60))
        // The owner asks for 120, the panel runs at 60: 60, not 120.
        assertEquals(60, HelperProtocol.effectiveFps(120, 60f, 120))
        // The encoder caps lower than the panel.
        assertEquals(30, HelperProtocol.effectiveFps(60, 60f, 30))
        // Unknown panel rate falls back to 60, not to the requested value.
        assertEquals(60, HelperProtocol.effectiveFps(90, 0f, null))
        // Never below 15 even if the owner asks for 1.
        assertEquals(15, HelperProtocol.effectiveFps(1, 60f, 4))
    }

    @Test
    fun smoothnessIsMeasuredAgainstTheRequestedRate() {
        // 60 fps expected: 10 s and 600 frames passes; 300 frames does not.
        assertTrue(HelperProtocol.smoothEnough(600, 10_000, 60))
        assertFalse(HelperProtocol.smoothEnough(300, 10_000, 60))
        // 30 fps expected after the switch: 300 frames in 10 s passes, 60 does not.
        assertTrue(HelperProtocol.smoothEnough(300, 10_000, 30))
        assertFalse(HelperProtocol.smoothEnough(120, 10_000, 30))
        // A zero-length window is a measurement error, not a pass.
        assertFalse(HelperProtocol.smoothEnough(100, 0, 60))
    }

    @Test
    fun commandsCarryOnlyValidatedFields() {
        assertEquals("frame /data/local/tmp/x.png", HelperProtocol.frameCommand("/data/local/tmp/x.png"))
        assertEquals("stream", HelperProtocol.streamCommand())
        assertEquals("stream 41234", HelperProtocol.streamCommand(41234))
        assertEquals("fps 30", HelperProtocol.fpsCommand(30))
        assertEquals("keyframe", HelperProtocol.keyframeCommand())
        assertEquals("stop", HelperProtocol.STOP_COMMAND)
        assertEquals("streamstop", HelperProtocol.STREAM_STOP_COMMAND)
    }
}
