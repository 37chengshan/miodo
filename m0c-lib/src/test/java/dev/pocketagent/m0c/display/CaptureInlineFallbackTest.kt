package dev.pocketagent.m0c.display

import dev.pocketagent.m0c.display.pairing.AdbShell
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque
import java.util.Base64

/**
 * LANE FRAME Item 2 + inline-first default (`1b20bcb8`): file-free `frameb64` inline capture over the existing
 * shell channel, with the `/data/local/tmp` file path kept as fallback when inline fails for a reason other than
 * `helper_noframe`.
 */
class CaptureInlineFallbackTest {

    private class InlineScriptedLive(
        private val inlinePayload: ByteArray?,
        private val inlineError: String? = null,
        private val interleaveHeartbeat: Boolean = true,
        private val answerFileWithError: Boolean = false,
        private val inlineAtMs: Long? = null,
        private val inlineSeq: Int? = null,
        private val stallFirstReply: Boolean = false,
    ) : AdbShell.LiveShell {
        val inbox = ArrayDeque<String>()
        var fileCommands = 0
        var inlineCommands = 0
        var lastInlineCommand: String? = null
        private var greeted = false
        private var currentBytes: ByteArray = ByteArray(0)
        private var currentOffset: Int = 0

        override fun write(data: ByteArray, length: Int) {
            val line = String(data, 0, length).trim()
            when {
                line == HelperProtocol.FRAME_B64_COMMAND || line.startsWith("${HelperProtocol.FRAME_B64_COMMAND} fresh ") -> {
                    inlineCommands++
                    lastInlineCommand = line
                    if (line.startsWith("frameb64 fresh ")) inbox.addLast("NOTE frame-reply=${line.substringAfterLast(' ')}\n")
                    if (stallFirstReply && inlineCommands == 1) {
                        inbox.addLast("FRAMEB64_BEGIN 12000 1080x2400 at=40000 seq=1\n")
                        return
                    }
                    val err = inlineError
                    val payload = inlinePayload
                    when {
                        err != null -> inbox.addLast("ERROR $err\n")
                        payload == null -> inbox.addLast("NOFRAME\n")
                        else -> {
                            val b64 = Base64.getEncoder().encodeToString(payload)
                            inbox.addLast(
                                "FRAMEB64_BEGIN ${payload.size} 1080x2400" +
                                    (inlineAtMs?.let { " at=$it" } ?: "") +
                                    (inlineSeq?.let { " seq=$it" } ?: "") + "\n",
                            )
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
                }
                line.startsWith("frame ") -> {
                    fileCommands++
                    if (answerFileWithError) {
                        inbox.addLast("ERROR frame-write SecurityException:denied\n")
                    } else {
                        inbox.addLast("FRAME ${line.removePrefix("frame ").trim()}\n")
                    }
                }
            }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            // Preserve unread bytes across chunked AdbShellSession.readLine(512) reads, just like a real byte stream.
            if (currentOffset >= currentBytes.size) {
                val next = if (!greeted) {
                    greeted = true
                    "OK display=4 size=1080x2400 flags=97737\n"
                } else {
                    inbox.pollFirst() ?: return 0
                }
                currentBytes = next.toByteArray()
                currentOffset = 0
            }
            val n = minOf(currentBytes.size - currentOffset, length)
            currentBytes.copyInto(buffer, offset, currentOffset, currentOffset + n)
            currentOffset += n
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
        // Red before: InlineScriptedLive.read discarded bytes beyond AdbShellSession's 512-byte read chunk,
        // truncating 2048-char FRAMEB64_DATA lines and causing captureInlinePng to return null in JVM tests.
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
    fun captureAnyPngUsesInlineWithoutCheckingTheFile() = runBlocking {
        // Inline-first default (1b20bcb8): captureAnyPng uses frameb64
        // directly without touching /data/local/tmp (fileCommands == 0).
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

        val first = device.captureAnyPng(lease, timeoutMs = 5_000L)
        assertNotNull(first)
        assertArrayEquals(expected, first)
        assertEquals("inline-first must not touch file path on success", 0, live.fileCommands)
        assertEquals(1, live.inlineCommands)

        val second = device.captureAnyPng(lease, timeoutMs = 5_000L)
        assertNotNull(second)
        assertArrayEquals(expected, second)
        assertEquals(0, live.fileCommands)
        assertEquals(2, live.inlineCommands)
    }

    @Test
    fun captureAnyPngFallsBackToFilePathWhenInlineFailsWithNonNoFrameError() = runBlocking {
        // Inline-first fallback: when inline fails with an error other than helper_noframe (e.g. older helper
        // rejecting frameb64), captureAnyPng falls back to the file path.
        var now = 1_000L
        val filePng = pngOf(10_000)
        val live = InlineScriptedLive(inlinePayload = null, inlineError = "unknown-cmd frameb64")
        val session = AdbShellSession(live)
        val device = LeaseVirtualDisplayDevice(
            transport = object : ShellTransport {
                override fun exec(command: String, timeoutMs: Int): String =
                    if (command.startsWith("stat -c %s ")) "${filePng.size}\n" else ""
                override fun pushFile(path: String, bytes: ByteArray, timeoutMs: Int) = Unit
                override fun readFile(path: String, timeoutMs: Int): ByteArray? = filePng
                override fun open(command: String, timeoutMs: Int): ShellSession = session
            },
            helperJarPath = "/data/local/tmp/pa-helper.jar",
            helperJarProvider = { ByteArray(0) },
            displaySpec = DisplaySpec(1080, 2400, 420),
            clock = { now += 200L; now },
        )
        val lease = (device.create(DebugConnectionId("c-inline-3"), DisplaySpec(1080, 2400, 420)) as DisplayCreation.Created).lease

        val result = device.captureAnyPng(lease, timeoutMs = 5_000L)

        assertNotNull("file fallback must succeed when inline fails with non-noframe error", result)
        assertArrayEquals(filePng, result)
        assertEquals(1, live.inlineCommands)
        assertEquals(1, live.fileCommands)
    }

    @Test
    fun captureAnyPngDoesNotFallBackToFilePathOnHelperNoFrame() = runBlocking {
        // When the helper explicitly answers NOFRAME, falling back to the file path would only burn the timeout.
        var now = 1_000L
        val live = InlineScriptedLive(inlinePayload = null)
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
        val lease = (device.create(DebugConnectionId("c-inline-4"), DisplaySpec(1080, 2400, 420)) as DisplayCreation.Created).lease

        val result = device.captureAnyPng(lease, timeoutMs = 5_000L)

        assertNull(result)
        assertEquals("helper_noframe", device.lastCaptureRefusal)
        assertEquals(1, live.inlineCommands)
        assertEquals("must not touch file path after helper_noframe", 0, live.fileCommands)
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

    @Test
    fun inlineHeaderCarriesFreshnessAndLegacyHeadersStayCompatible() {
        // Red before: the header carried only dimensions, so an old still and a live picture were
        // indistinguishable. `at` and `seq` are optional so a pre-metadata helper still parses.
        val timed = HelperProtocol.parse("FRAMEB64_BEGIN 100 10x10 at=900 seq=7")
        assertTrue(timed is HelperProtocol.Reply.FrameB64Begin)
        timed as HelperProtocol.Reply.FrameB64Begin
        assertEquals(900L, timed.capturedAtMs)
        assertEquals(7, timed.seq)

        val legacy = HelperProtocol.parse("FRAMEB64_BEGIN 100 10x10")
        assertTrue(legacy is HelperProtocol.Reply.FrameB64Begin)
        assertNull((legacy as HelperProtocol.Reply.FrameB64Begin).capturedAtMs)
        assertNull(legacy.seq)
    }

    @Test
    fun invalidFreshnessFieldsAreRefusedAndAgeClampsFuture() {
        assertTrue(HelperProtocol.parse("FRAMEB64_BEGIN 100 10x10 at=nope") is HelperProtocol.Reply.Failed)
        assertTrue(HelperProtocol.parse("FRAMEB64_BEGIN 100 10x10 seq=-1") is HelperProtocol.Reply.Failed)
        assertEquals(100L, HelperProtocol.frameAgeMs(900L, 1_000L))
        assertEquals(0L, HelperProtocol.frameAgeMs(1_100L, 1_000L))
        assertNull(HelperProtocol.frameAgeMs(null, 1_000L))
        assertNull(HelperProtocol.frameAgeMs(900L, 0L))
    }

    @Test
    fun captureRecordsTheHelpersFrameAgeAndSequence() = runBlocking {
        // Red before: capture returned bytes but left the app unable to say whether the display had produced
        // a new picture during a 15 s stays-alive probe.
        val expected = pngOf(12_000)
        val live = InlineScriptedLive(inlinePayload = expected, inlineAtMs = 3_000L, inlineSeq = 42)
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
            clock = { 5_000L },
        )
        val lease = (device.create(DebugConnectionId("c-inline-age"), DisplaySpec(1080, 2400, 420)) as DisplayCreation.Created).lease

        val actual = device.captureInlinePng(lease, timeoutMs = 5_000L)

        assertNotNull(actual)
        assertArrayEquals(expected, actual)
        assertEquals("none", device.lastCaptureRefusal)
        assertEquals(2_000L, device.lastCaptureAgeMs)
        assertEquals(42, device.lastCaptureSeq)
    }

    @Test
    fun actionStillsRejectOldAndUnstampedFramesWithoutUsingCachedFile() = runBlocking {
        val payload = pngOf(12_000)
        for ((at, seq) in listOf(10_000L to 28, null to null, 39_750L to 29)) {
            val live = InlineScriptedLive(inlinePayload = payload, inlineAtMs = at, inlineSeq = seq)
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
                clock = { 40_000L },
            )
            val lease = (device.create(DebugConnectionId("fresh"), DisplaySpec(1080, 2400, 420)) as DisplayCreation.Created).lease

            val actual = device.captureInlinePng(lease, requireFresh = true)

            assertEquals("frameb64 fresh 38000 1", live.lastInlineCommand)
            assertEquals(0, live.fileCommands)
            if (seq == 29) {
                assertArrayEquals(payload, actual)
                assertEquals(seq, device.lastCaptureSeq)
            } else {
                assertNull(actual)
                assertEquals("vd_frame_stale", device.lastCaptureRefusal)
            }
        }
    }

    @Test
    fun timedOutReplyCannotSatisfyTheNextFreshFrameRequest() = runBlocking {
        val payload = pngOf(12_000)
        val live = InlineScriptedLive(payload, inlineAtMs = 40_000L, inlineSeq = 2, stallFirstReply = true)
        val session = AdbShellSession(live)
        var uptime = 40_000L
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
            clock = { 1_700_000_000_000L },
            captureClock = { uptime.also { uptime += 5 } },
        )
        val lease = (device.create(DebugConnectionId("fresh"), DisplaySpec(1080, 2400, 420)) as DisplayCreation.Created).lease
        assertNull(device.captureInlinePng(lease, timeoutMs = 60, requireFresh = true))
        assertEquals("inline_timeout", device.lastCaptureRefusal)
        repeat(80) { live.inbox.addLast("FRAMEB64_DATA AAAAAAAA\n") }
        live.inbox.addLast("FRAMEB64_END\n")
        assertArrayEquals(payload, device.captureInlinePng(lease, requireFresh = true))
        assertEquals(2, device.lastCaptureSeq)
    }

    @Test
    fun staticScreenReusesPostMutationFrameWhileRejectingPreMutationFrame() = runBlocking {
        val payload = pngOf(12_000)
        // Static page: mutated at 10_000, rendered at 10_400, captured at 40_000 (29.6 s idle, zero new mutations).
        val staticValid = InlineScriptedLive(inlinePayload = payload, inlineAtMs = 10_400L, inlineSeq = 4)
        val validDevice = LeaseVirtualDisplayDevice(
            transport = object : ShellTransport {
                override fun exec(command: String, timeoutMs: Int): String = ""
                override fun pushFile(path: String, bytes: ByteArray, timeoutMs: Int) = Unit
                override fun readFile(path: String, timeoutMs: Int): ByteArray? = null
                override fun open(command: String, timeoutMs: Int): ShellSession = AdbShellSession(staticValid)
            },
            helperJarPath = "/data/local/tmp/pa-helper.jar",
            helperJarProvider = { ByteArray(0) },
            displaySpec = DisplaySpec(1080, 2400, 420),
            clock = { 40_000L },
        )
        val validLease = (validDevice.create(DebugConnectionId("static-ok"), DisplaySpec(1080, 2400, 420)) as DisplayCreation.Created).lease
        val accepted = validDevice.captureInlinePng(validLease, requireFresh = true, lastMutationAtMs = 10_000L)
        assertEquals("frameb64 fresh 38000 10000 1", staticValid.lastInlineCommand)
        assertArrayEquals(payload, accepted)
        assertEquals("none", validDevice.lastCaptureRefusal)

        // Pre-mutation frame: tap happened at 39_500, helper only has a buffer from 39_200 (only 800 ms old, but stale!).
        val preMutation = InlineScriptedLive(inlinePayload = payload, inlineAtMs = 39_200L, inlineSeq = 5)
        val staleDevice = LeaseVirtualDisplayDevice(
            transport = object : ShellTransport {
                override fun exec(command: String, timeoutMs: Int): String = ""
                override fun pushFile(path: String, bytes: ByteArray, timeoutMs: Int) = Unit
                override fun readFile(path: String, timeoutMs: Int): ByteArray? = null
                override fun open(command: String, timeoutMs: Int): ShellSession = AdbShellSession(preMutation)
            },
            helperJarPath = "/data/local/tmp/pa-helper.jar",
            helperJarProvider = { ByteArray(0) },
            displaySpec = DisplaySpec(1080, 2400, 420),
            clock = { 40_000L },
        )
        val staleLease = (staleDevice.create(DebugConnectionId("pre-mut"), DisplaySpec(1080, 2400, 420)) as DisplayCreation.Created).lease
        val rejected = staleDevice.captureInlinePng(staleLease, requireFresh = true, lastMutationAtMs = 39_500L)
        assertEquals("frameb64 fresh 39500 39500 1", preMutation.lastInlineCommand)
        assertNull(rejected)
        assertEquals("vd_frame_stale", staleDevice.lastCaptureRefusal)
    }

    @Test
    fun moreThanSixteenLeftoverBase64LinesDoNotPoisonFileFallback() = runBlocking {
        var now = 1_000L
        val filePng = pngOf(10_000)
        val inbox = ArrayDeque<String>()
        var greeted = false
        var current = ByteArray(0)
        var offset = 0
        var fileStatReady = false
        val live = object : AdbShell.LiveShell {
            override fun readyBytes(): Int = (current.size - offset) + inbox.sumOf { it.length } + if (greeted) 0 else 1

            override fun write(data: ByteArray, length: Int) {
                val cmd = String(data, 0, length).trim()
                when {
                    cmd == HelperProtocol.FRAME_B64_COMMAND -> inbox.addLast("ERROR unknown-cmd frameb64\n")
                    cmd.startsWith("frame ") -> {
                        val path = cmd.removePrefix("frame ").trim()
                        // Simulate 40 late FRAMEB64_DATA lines arriving ahead of the file path's FRAME answer.
                        repeat(40) { inbox.addLast("FRAMEB64_DATA BBBBBBBB\n") }
                        inbox.addLast("FRAMEB64_END\n")
                        inbox.addLast("FRAME $path 1080x2400\n")
                        fileStatReady = true
                    }
                }
            }

            override fun read(buffer: ByteArray, dstOffset: Int, length: Int): Int {
                if (offset >= current.size) {
                    val next = if (!greeted) {
                        greeted = true
                        "OK display=4 size=1080x2400 flags=97737\n"
                    } else {
                        inbox.pollFirst() ?: return 0
                    }
                    current = next.toByteArray()
                    offset = 0
                }
                val n = minOf(current.size - offset, length)
                current.copyInto(buffer, dstOffset, offset, offset + n)
                offset += n
                return n
            }

            override fun close() = Unit
        }
        val session = AdbShellSession(live)
        val device = LeaseVirtualDisplayDevice(
            transport = object : ShellTransport {
                override fun exec(command: String, timeoutMs: Int): String =
                    if (command.startsWith("stat -c %s ") && fileStatReady) "${filePng.size}\n" else ""
                override fun pushFile(path: String, bytes: ByteArray, timeoutMs: Int) = Unit
                override fun readFile(path: String, timeoutMs: Int): ByteArray? = filePng
                override fun open(command: String, timeoutMs: Int): ShellSession = session
            },
            helperJarPath = "/data/local/tmp/pa-helper.jar",
            helperJarProvider = { ByteArray(0) },
            displaySpec = DisplaySpec(1080, 2400, 420),
            clock = { now += 50L; now },
        )
        val lease = (device.create(DebugConnectionId("c-drain-fallback"), DisplaySpec(1080, 2400, 420)) as DisplayCreation.Created).lease
        // Also leave 80 buffered FRAMEB64_DATA lines before captureAnyPng starts (exceeding the old 16-line drain cap).
        inbox.addLast("FRAMEB64_BEGIN 12000 1080x2400 at=500 seq=1\n")
        repeat(80) { inbox.addLast("FRAMEB64_DATA AAAAAAAA\n") }
        inbox.addLast("FRAMEB64_END\n")

        val actual = device.captureAnyPng(lease, timeoutMs = 2_000L)
        assertNotNull("file fallback must drain >16 leftover base64 lines and read FRAME ready", actual)
        assertArrayEquals(filePng, actual)
        assertEquals("none", device.lastCaptureRefusal)
    }
}
