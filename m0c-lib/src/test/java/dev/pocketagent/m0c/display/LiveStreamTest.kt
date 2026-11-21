package dev.pocketagent.m0c.display

import dev.pocketagent.m0c.display.pairing.AdbShell
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * vivo 11-21: every helper command failed with `write refused: 0x45545257` (WRTE) — the helper's own output arrived
 * while a write waited for its OKAY, and both the write and that output were lost.
 */
class LiveStreamTest {
    private val okay = 0x59414B4F
    private val wrte = 0x45545257

    private fun frame(command: Int, arg0: Int, arg1: Int, data: ByteArray = ByteArray(0)): ByteArray {
        val crc = java.util.zip.CRC32().apply { update(data) }.value.toInt()
        return ByteBuffer.allocate(24 + data.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(command).putInt(arg0).putInt(arg1).putInt(data.size).putInt(crc)
            .putInt(command.inv()).put(data).array()
    }

    private fun stream(vararg frames: ByteArray): AdbShell.LiveStream {
        val bytes = ByteArrayOutputStream().apply { frames.forEach { write(it) } }.toByteArray()
        return AdbShell.LiveStream(DataInputStream(ByteArrayInputStream(bytes)), ByteArrayOutputStream(), 7, null, null)
    }

    @Test
    fun outputThatArrivesBeforeTheWritesOkayIsKeptNotTakenForARefusal() {
        val s = stream(frame(wrte, 7, 1, "FRAME /x.png 1x1\n".toByteArray()), frame(okay, 7, 1))
        val cmd = "frame /x.png\n".toByteArray()
        s.write(cmd, cmd.size)
        val buf = ByteArray(64)
        val n = s.read(buf, 0, buf.size)
        assertEquals("FRAME /x.png 1x1\n", String(buf, 0, n))
    }

    @Test
    fun aPacketLargerThanTheBufferKeepsItsRemainder() {
        val s = stream(frame(wrte, 7, 1, "abcdefgh".toByteArray()))
        val buf = ByteArray(3)
        val first = String(buf, 0, s.read(buf, 0, 3))
        val second = String(buf, 0, s.read(buf, 0, 3))
        val third = String(buf, 0, s.read(buf, 0, 3))
        assertEquals("abcdefgh", first + second + third)
    }
}
