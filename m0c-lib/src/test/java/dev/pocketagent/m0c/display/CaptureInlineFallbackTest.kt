package dev.pocketagent.m0c.display

import dev.pocketagent.m0c.display.pairing.AdbShell
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque
import java.util.Base64

/**
 * LANE FRAME Item 2: file-free `frameb64` inline capture fallback over the existing shell channel.
 *
 * Red-before baseline:
 *  - On vivo Android 17, `/data/local/tmp/pa-frame-*.png` never appeared (`file_never_appeared`), leaving
 *    `captureDisplayStill` / `screenshotPng` / `readVisibleText` / `checkScreen` with `null` even while the
 *    helper's `ImageReader` was actively delivering frames to the H.264 stream.
 *  - There was no file-free capture path (`frameb64`) or automatic promotion once the file path failed.
 */
class CaptureInlineFallbackTest {

    private class InlineScriptedLive(
        private val inlinePayload: ByteArray?,
        private val interleaveHeartbeat: Boolean = true,
        private val answerFileWithError: Boolean = false,
    ) : AdbShell.LiveShell {
        val inbox = ArrayDeque<String>()
        var fileCommands = 0
        var inlineCommands = 0
        private var greeted = false
        /** A line larger than the caller's read buffer: the rest must come back on the next read. */
        private var pending = ""

        override fun write(data: ByteArray, length: Int) {
            val line = String(data, 0, length).trim()
            when {
                line == HelperProtocol.FRAME_B64_COMMAND -> {
                    inlineCommands++
                    val payload = inlinePayload
                    if (payload == null) {
                        inbox.addLast("NOFRAME\n")
                    } else {
                        val b64 = Base64.getEncoder().encodeToString(payload)
                        inbox.addLast("FRAMEB64_BEGIN ${payload.size} 1080x2400\n")
                        var off = 0
                        var chunkIndex = 0
                        while (off < b64.length) {
                            if (interleaveHeartbeat && chunkIndex == 1) {
                                inbox.addLast("HB 4\n")
                            }
                            val end = minOf(off + 2048, b64.length)
                            inbox.addLast("FRAMEB64_DATA ${b64.substring(off, end)}\n")
                            off = end
                            chunkIndex++
                        }
                        inbox.addLast("FRAMEB64_END\n")
                    }
                }
                line.startsWith("frame ") -> {
                    fileCommands++
                    if (answerFileWithError) {
                        inbox.addLast("ERROR frame-write SecurityException:denied\n")
                    }
                }
            }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (!greeted) {
                greeted = true
                val head = "OK display=4 size=1080x2400 flags=97737\n"
                val bytes = head.toByteArray()
                val n = minOf(bytes.size, length)
                bytes.copyInto(buffer, offset, 0, n)
                return n
            }
            if (pending.isEmpty()) pending = inbox.pollFirst() ?: return 0
            val n = minOf(pending.length, length)
            pending.toByteArray().copyInto(buffer, offset, 0, n)
            pending = pending.substring(n)
            return n
        }

        override fun close() = Unit
    }

    private fun pngOf(size: Int): ByteArray {
        val bytes = ByteArray(size) { (it % 251).toByte() }
        bytes[0] = 0x89.toByte()
        bytes[1] = 0x50
        bytes[2] = 0x4E
        bytes[3] = 0x47
        bytes[size - 8] = 'I'.code.toByte()
        bytes[size - 7] = 'E'.code.toByte()
        bytes[size - 6] = 'N'.code.toByte()
        bytes[size - 5] = 'D'.code.toByte()
        return bytes
    }

    @Test
    fun captureInlinePngDecodesChunkedBase64AndSkipsInterleavedHeartbeats() = runBlocking {
        // Red before: HelperProtocol had no FRAMEB64_* replies and LeaseVirtualDisplayDevice had no captureInlinePng.
        var now = 1_000L
        val expected = pngOf(12_000)
        val live = InlineScriptedLive(inlinePayload = expected, interleaveHeartbeat = true)
        val session = AdbShellSession(live)
        val device = LeaseVirtualDisplayDevice(
            transport = object : ShellTransport {
                override fun exec(command: String, timeoutMs: Int): String = ""
                override fun pushFile(path: String, bytes: ByteArray, timeoutMs: Int) = Unit
                override fun readFile(path: String, timeoutMs: Int): ByteArray? = null
                override fun open(command: String, timeoutMs: Int): ShellSession = session
            },
            helperJarPath = "/data/local/tmp/pa-helper.jar",
            helperJarProvider = { ByteArray(0) },
            displaySpec = DisplaySpec(1080, 2400, 420),
            clock = { now += 10L; now },
        )
        val lease = (device.create(DebugConnectionId("c-inline-1"), DisplaySpec(1080, 2400, 420)) as DisplayCreation.Created).lease

        val actual = device.captureInlinePng(lease, timeoutMs = 5_000L)

        assertNotNull(actual)
        assertArrayEquals(expected, actual)
        assertEquals("none", device.lastCaptureRefusal)
    }

    @Test
    fun captureBestStillPngFallsBackToInlineOnFileFailureAndPromotesInline() = runBlocking {
        // Red before: file failure returned null every time and repeated the broken /data/local/tmp path on every step.
        var now = 1_000L
        val expected = pngOf(10_000)
        val live = InlineScriptedLive(inlinePayload = expected, answerFileWithError = true)
        val session = AdbShellSession(live)
        val device = LeaseVirtualDisplayDevice(
            transport = object : ShellTransport {
                override fun exec(command: String, timeoutMs: Int): String = ""
                override fun pushFile(path: String, bytes: ByteArray, timeoutMs: Int) = Unit
                override fun readFile(path: String, timeoutMs: Int): ByteArray? = null
                override fun open(command: String, timeoutMs: Int): ShellSession = session
            },
            helperJarPath = "/data/local/tmp/pa-helper.jar",
            helperJarProvider = { ByteArray(0) },
            displaySpec = DisplaySpec(1080, 2400, 420),
            clock = { now += 20L; now },
        )
        val lease = (device.create(DebugConnectionId("c-inline-2"), DisplaySpec(1080, 2400, 420)) as DisplayCreation.Created).lease

        assertTrue("vivo 11-28: inline capture is first by default", device.preferInlineCapture)
        val first = device.captureBestStillPng(lease, timeoutMs = 5_000L)
        assertNotNull(first)
        assertArrayEquals(expected, first)
        assertEquals("inline is tried before the broken file path", 0, live.fileCommands)
        assertEquals(1, live.inlineCommands)

        // Second call is still inline-first and does not touch the broken file path.
        val second = device.captureBestStillPng(lease, timeoutMs = 5_000L)
        assertNotNull(second)
        assertArrayEquals(expected, second)
        assertEquals("must not retry broken file path", 0, live.fileCommands)
        assertEquals(2, live.inlineCommands)
    }

    @Test
    fun protocolRejectsOversizedInlineHeaderAndReadReplySkipsStrayInlineLines() {
        // Bounded memory: inline header above MAX_INLINE_PNG_BYTES must be rejected at parse time.
        val oversized = HelperProtocol.parse("FRAMEB64_BEGIN ${HelperProtocol.MAX_INLINE_PNG_BYTES + 1} 1080x2400")
        assertTrue("oversized header must fail", oversized is HelperProtocol.Reply.Failed)

        // Stray FRAMEB64_* lines left in stdout must not poison a subsequent stream/fps command.
        val stray = ArrayDeque(
            listOf(
                "FRAMEB64_BEGIN 100 10x10\n",
                "FRAMEB64_DATA AAAA\n",
                "FRAMEB64_END\n",
                "STREAMING 45123 fps=60\n",
            ),
        )
        val session = AdbShellSession(
            object : AdbShell.LiveShell {
                override fun write(data: ByteArray, length: Int) = Unit
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val next = stray.pollFirst() ?: return 0
                    val bytes = next.toByteArray()
                    val n = minOf(bytes.size, length)
                    bytes.copyInto(buffer, offset, 0, n)
                    return n
                }
                override fun close() = Unit
            },
        )
        val device = LeaseVirtualDisplayDevice(
            transport = object : ShellTransport {
                override fun exec(command: String, timeoutMs: Int): String = ""
                override fun pushFile(path: String, bytes: ByteArray, timeoutMs: Int) = Unit
                override fun readFile(path: String, timeoutMs: Int): ByteArray? = null
                override fun open(command: String, timeoutMs: Int): ShellSession = session
            },
            helperJarPath = "/data/local/tmp/pa-helper.jar",
            helperJarProvider = { ByteArray(0) },
            displaySpec = DisplaySpec(1080, 2400, 420),
            clock = { 0L },
        )
        assertEquals(HelperProtocol.Reply.Streaming(45123, 60), device.readReply(session, timeoutMs = 1_000))
    }
}
