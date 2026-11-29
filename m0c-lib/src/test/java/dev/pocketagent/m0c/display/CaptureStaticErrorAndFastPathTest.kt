package dev.pocketagent.m0c.display

import dev.pocketagent.m0c.display.pairing.AdbShell
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque

/**
 * LANE FRAME Item 1: static capture error surfacing and atomic-write fast path.
 *
 * Red-before baseline:
 *  - `LeaseVirtualDisplayDevice.readNoFrame` ignored `ERROR frame-write ...` (`Reply.Failed`), so a helper write
 *    failure on Android 17 spun until the 5 s deadline and misreported `file_never_appeared`.
 *  - `awaitFrameFile` always waited 1,200 ms of `stableSince` even after the helper confirmed an atomic `FRAME` write.
 */
class CaptureStaticErrorAndFastPathTest {

    private class ScriptedLive(
        private val onFrame: () -> String?,
    ) : AdbShell.LiveShell {
        val inbox = ArrayDeque<String>()
        private var greeted = false

        override fun write(data: ByteArray, length: Int) {
            val line = String(data, 0, length).trim()
            if (line.startsWith("frame")) {
                onFrame()?.let { inbox.addLast(it + "\n") }
            }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (!greeted) {
                greeted = true
                val head = "OK display=4 size=1080x1920 flags=97737\n"
                val bytes = head.toByteArray()
                val n = minOf(bytes.size, length)
                bytes.copyInto(buffer, offset, 0, n)
                return n
            }
            val next = inbox.pollFirst() ?: return 0
            val bytes = next.toByteArray()
            val n = minOf(bytes.size, length)
            bytes.copyInto(buffer, offset, 0, n)
            return n
        }

        override fun close() = Unit
    }

    private fun pngOf(size: Int): ByteArray {
        val bytes = ByteArray(size) { 0x41 }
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
    fun helperWriteErrorEndsWaitImmediatelyWithSpecificReason() = runBlocking {
        // Red before: ERROR frame-write was ignored by readNoFrame, causing a 5 s spin to file_never_appeared.
        var now = 1_000L
        val live = ScriptedLive { "ERROR frame-write FileNotFoundException:/data/local/tmp/x.png" }
        val session = AdbShellSession(live)
        val device = LeaseVirtualDisplayDevice(
            transport = object : ShellTransport {
                override fun exec(command: String, timeoutMs: Int): String {
                    now += 40L
                    return ""
                }
                override fun pushFile(path: String, bytes: ByteArray, timeoutMs: Int) = Unit
                override fun readFile(path: String, timeoutMs: Int): ByteArray? = null
                override fun open(command: String, timeoutMs: Int): ShellSession = session
            },
            helperJarPath = "/data/local/tmp/pa-helper.jar",
            helperJarProvider = { ByteArray(0) },
            displaySpec = DisplaySpec(1080, 1920, 420),
            clock = { now },
        )
        val lease = (device.create(DebugConnectionId("c1"), DisplaySpec(1080, 1920, 420)) as DisplayCreation.Created).lease

        val result = device.capturePreviewPng(lease, timeoutMs = 5_000L)

        assertNull(result)
        assertTrue("expected helper_error refusal, got ${device.lastCaptureRefusal}", device.lastCaptureRefusal.startsWith("helper_error:ERROR frame-write"))
        assertTrue("should stop immediately without burning 5s deadline (elapsed=${now - 1_000L})", now - 1_000L < 1_000L)
    }

    @Test
    fun helperConfirmedFrameReadsImmediatelyWithout1200msStabilityWait() = runBlocking {
        // Red before: awaitFrameFile always waited >= 1200ms after first seeing the file size.
        var now = 1_000L
        val png = pngOf(9_000)
        val live = ScriptedLive { "FRAME /data/local/tmp/pa-frame-c2.png 1080x1920" }
        val session = AdbShellSession(live)
        val device = LeaseVirtualDisplayDevice(
            transport = object : ShellTransport {
                override fun exec(command: String, timeoutMs: Int): String {
                    now += 20L
                    return if (command.startsWith("stat")) png.size.toString() else ""
                }
                override fun pushFile(path: String, bytes: ByteArray, timeoutMs: Int) = Unit
                override fun readFile(path: String, timeoutMs: Int): ByteArray? = png
                override fun open(command: String, timeoutMs: Int): ShellSession = session
            },
            helperJarPath = "/data/local/tmp/pa-helper.jar",
            helperJarProvider = { ByteArray(0) },
            displaySpec = DisplaySpec(1080, 1920, 420),
            clock = { now },
        )
        val lease = (device.create(DebugConnectionId("c2"), DisplaySpec(1080, 1920, 420)) as DisplayCreation.Created).lease

        val result = device.capturePreviewPng(lease, timeoutMs = 5_000L)

        assertNotNull(result)
        assertEquals(9_000, result!!.size)
        assertTrue("confirmed atomic FRAME should skip 1200ms stability delay (elapsed=${now - 1_000L})", now - 1_000L < 500L)
    }
}
