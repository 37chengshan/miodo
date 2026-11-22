package dev.pocketagent.m0c.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * M01b: the helper's H.264 stream framing, on a plain JVM.
 *
 * The rules here are the ones that would otherwise be discovered on a phone: a socket read can split a header or a
 * payload anywhere, a declared length is not trustworthy, and a stopped reader must never paint a late frame into the
 * next task's window. Nothing in this file touches a codec or a real socket.
 */
class LiveStreamReaderTest {

    private fun headerAndPayload(flags: Int, payload: ByteArray, ptsUs: Long = 0L): ByteArray {
        val out = ByteArray(HelperProtocol.FRAME_HEADER_BYTES + payload.size)
        out[0] = flags.toByte()
        val len = payload.size
        out[1] = (len shr 24).toByte()
        out[2] = (len shr 16).toByte()
        out[3] = (len shr 8).toByte()
        out[4] = len.toByte()
        for (i in 0 until 8) out[5 + i] = (ptsUs shr (8 * (7 - i))).toByte()
        System.arraycopy(payload, 0, out, HelperProtocol.FRAME_HEADER_BYTES, payload.size)
        return out
    }

    /** Hands out at most [chunk] bytes per read, so every header/payload boundary is crossed mid-read. */
    private class ChunkedStream(private val bytes: ByteArray, private val chunk: Int) : InputStream() {
        private var at = 0
        var closed = false
        override fun read(): Int = error("unused")
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (at >= bytes.size) return -1
            val n = minOf(len, chunk, bytes.size - at)
            System.arraycopy(bytes, at, b, off, n)
            at += n
            return n
        }
        override fun close() { closed = true }
    }

    private class Collected {
        val configs = mutableListOf<ByteArray>()
        val frames = mutableListOf<LiveStreamReader.Frame>()
    }

    private fun read(bytes: ByteArray, chunk: Int = 3): Pair<LiveStreamReader.End, Collected> {
        val collected = Collected()
        val stream = ChunkedStream(bytes, chunk)
        val reader = LiveStreamReader(
            input = stream,
            onConfig = { collected.configs += it },
            onFrame = { collected.frames += it },
        )
        return reader.run() to collected
    }

    @Test
    fun parsesFramesSplitAcrossReads() {
        val config = byteArrayOf(1, 2, 3, 4)
        val key = byteArrayOf(10, 11, 12, 13, 14)
        val normal = byteArrayOf(20, 21, 22)
        val bytes = headerAndPayload(HelperProtocol.FRAME_FLAG_CONFIG, config, ptsUs = 7L) +
            headerAndPayload(HelperProtocol.FRAME_FLAG_KEY, key, ptsUs = 16_000L) +
            headerAndPayload(0, normal, ptsUs = 33_000L)

        val (end, collected) = read(bytes, chunk = 3)

        assertEquals(LiveStreamReader.End.Eof, end)
        assertEquals(listOf(config.toList()), collected.configs.map { it.toList() })
        assertEquals(2, collected.frames.size)
        assertEquals(HelperProtocol.FRAME_FLAG_KEY, collected.frames[0].flags)
        assertTrue(collected.frames[0].keyFrame)
        assertEquals(16_000L, collected.frames[0].ptsUs)
        assertEquals(key.toList(), collected.frames[0].bytes.toList())
        assertFalse(collected.frames[1].keyFrame)
        assertEquals(33_000L, collected.frames[1].ptsUs)
        assertEquals(normal.toList(), collected.frames[1].bytes.toList())
    }

    @Test
    fun configAndKeyFlagsAreKept() {
        val config = byteArrayOf(5, 6)
        val key = byteArrayOf(9, 8, 7)
        val (end, collected) = read(
            headerAndPayload(HelperProtocol.FRAME_FLAG_CONFIG or HelperProtocol.FRAME_FLAG_KEY, config) +
                headerAndPayload(HelperProtocol.FRAME_FLAG_KEY, key),
            chunk = 4,
        )
        assertEquals(LiveStreamReader.End.Eof, end)
        assertEquals("a config unit is delivered only as config", 1, collected.configs.size)
        assertEquals(config.toList(), collected.configs.single().toList())
        assertEquals("and never also as a picture", 1, collected.frames.size)
        assertEquals(HelperProtocol.FRAME_FLAG_KEY, collected.frames.single().flags)
    }

    @Test
    fun oversizeLengthClosesTheStream() {
        val huge = LiveStreamReader.MAX_FRAME_BYTES + 1
        val header = ByteArray(HelperProtocol.FRAME_HEADER_BYTES)
        header[1] = (huge shr 24).toByte()
        header[2] = (huge shr 16).toByte()
        header[3] = (huge shr 8).toByte()
        header[4] = huge.toByte()
        val stream = ChunkedStream(header, chunk = header.size)
        val reader = LiveStreamReader(stream)
        val end = reader.run()

        assertEquals(LiveStreamReader.End.Error("oversize_frame"), end)
        assertTrue("the input must be closed on a protocol error", stream.closed)
        assertTrue("the limit is the 4 MiB contract", LiveStreamReader.MAX_FRAME_BYTES == 4 * 1024 * 1024)

        // A negative length (high bit set) is not a length at all.
        val negative = ByteArray(HelperProtocol.FRAME_HEADER_BYTES)
        negative[1] = 0xFF.toByte()
        negative[2] = 0xFF.toByte()
        negative[3] = 0xFF.toByte()
        negative[4] = 0xFF.toByte()
        val negativeStream = ChunkedStream(negative, chunk = negative.size)
        assertEquals(LiveStreamReader.End.Error("bad_frame_header"), LiveStreamReader(negativeStream).run())
        assertTrue(negativeStream.closed)
    }

    @Test
    fun eofEndsWithoutCallback() {
        val stream = ChunkedStream(ByteArray(0), chunk = 8)
        val calls = mutableListOf<String>()
        val end = LiveStreamReader(
            input = stream,
            onConfig = { calls += "config" },
            onFrame = { calls += "frame" },
        ).run()
        assertEquals(LiveStreamReader.End.Eof, end)
        assertTrue("EOF delivers no picture", calls.isEmpty())
        assertTrue("and the input is closed", stream.closed)
    }

    @Test
    fun stoppedReaderNeverCallsBack() {
        // A stream whose first read blocks until the test stops it, then hands over a complete key frame anyway.
        val key = ByteArray(16) { 3 }
        val bytes = headerAndPayload(HelperProtocol.FRAME_FLAG_KEY, key)
        val stream = object : InputStream() {
            val entered = CountDownLatch(1)
            private val released = CountDownLatch(1)
            private var at = 0
            var closed = false
            override fun read(): Int = error("unused")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                entered.countDown()
                released.await()
                if (at >= bytes.size) return -1
                val n = minOf(len, bytes.size - at)
                System.arraycopy(bytes, at, b, off, n)
                at += n
                return n
            }
            override fun close() { closed = true; released.countDown() }
        }
        val collected = Collected()
        val reader = LiveStreamReader(
            input = stream,
            onConfig = { collected.configs += it },
            onFrame = { collected.frames += it },
        )
        val thread = Thread { reader.run() }.apply { isDaemon = true; start() }
        assertTrue("the reader must be inside a read", stream.entered.await(1, TimeUnit.SECONDS))
        reader.stop()
        thread.join(2_000)
        assertFalse("stop must unblock the read", thread.isAlive)
        assertTrue("a stopped reader delivers nothing", collected.frames.isEmpty() && collected.configs.isEmpty())
        assertTrue(stream.closed)
    }
}
