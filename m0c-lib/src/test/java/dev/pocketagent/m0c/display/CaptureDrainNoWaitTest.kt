package dev.pocketagent.m0c.display

import dev.pocketagent.m0c.display.pairing.AdbShell
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.util.ArrayDeque
import java.util.Base64

/**
 * tt 11-30: every virtual-display screenshot cost ~8 s on the vivo and 7.6 s on the emulator while the frame itself
 * arrived in under 0.1 s. The stale-reply drain before `frameb64` read 16 times even when nothing was waiting, and
 * each of those reads waits the socket's 500 ms on a device. Here an empty read is counted: the drain must make none.
 */
class CaptureDrainNoWaitTest {

    private class CountingLive(private val payload: ByteArray) : AdbShell.LiveShell {
        private val inbox = ArrayDeque<String>()
        private var current = ByteArray(0)
        private var offset = 0
        private var greeted = false
        private var commandSent = false
        var emptyReadsBeforeCommand = 0

        override fun write(data: ByteArray, length: Int) {
            if (String(data, 0, length).trim() != HelperProtocol.FRAME_B64_COMMAND) return
            commandSent = true
            val b64 = Base64.getEncoder().encodeToString(payload)
            inbox.addLast("FRAMEB64_BEGIN ${payload.size} 1080x2400\n")
            b64.chunked(4096).forEach { inbox.addLast("FRAMEB64_DATA $it\n") }
            inbox.addLast("FRAMEB64_END\n")
        }

        override fun readyBytes(): Int = (current.size - offset) + inbox.sumOf { it.length } + if (greeted) 0 else 1

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (this.offset >= current.size) {
                val next = if (!greeted) {
                    greeted = true
                    "OK display=4 size=1080x2400 flags=97737\n"
                } else {
                    inbox.pollFirst() ?: run {
                        // On a device this read is where 500 ms went.
                        if (!commandSent) emptyReadsBeforeCommand++
                        return 0
                    }
                }
                current = next.toByteArray()
                this.offset = 0
            }
            val n = minOf(current.size - this.offset, length)
            current.copyInto(buffer, offset, this.offset, this.offset + n)
            this.offset += n
            return n
        }

        override fun close() = Unit
    }

    @Test
    fun inlineCaptureDoesNotReadAnEmptyChannelBeforeAsking() = runBlocking {
        var now = 1_000L
        val png = ByteArray(9_000) { (it % 251).toByte() }.also {
            it[0] = 0x89.toByte(); it[1] = 0x50; it[2] = 0x4E; it[3] = 0x47
            it[it.size - 8] = 'I'.code.toByte(); it[it.size - 7] = 'E'.code.toByte()
            it[it.size - 6] = 'N'.code.toByte(); it[it.size - 5] = 'D'.code.toByte()
        }
        val live = CountingLive(png)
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
            clock = { now += 1L; now },
            log = { println(it) },
        )
        val lease = (device.create(DebugConnectionId("c-drain"), DisplaySpec(1080, 2400, 420)) as DisplayCreation.Created).lease
        live.emptyReadsBeforeCommand = 0

        val frame = device.captureInlinePng(lease, timeoutMs = 5_000L, minBytes = 64)

        assertNotNull("refusal=${device.lastCaptureRefusal}", frame)
        assertEquals(0, live.emptyReadsBeforeCommand)
    }
}
