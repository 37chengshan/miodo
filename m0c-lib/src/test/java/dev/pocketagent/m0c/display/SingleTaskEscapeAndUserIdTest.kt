package dev.pocketagent.m0c.display

import com.pocketagent.helper.DisplayAwake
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

class SingleTaskEscapeAndUserIdTest {

    @Test
    fun `atmsCommand appends optional clone userId such as vivo 999`() {
        val primaryCmd = LeaseLaunch.atmsCommand(
            displayId = 2,
            pkg = "com.tencent.mm",
            activity = "com.tencent.mm.ui.LauncherUI",
            jarPath = "/data/local/tmp/pa-launch-abc123.jar",
        )
        assertEquals(
            "CLASSPATH=/data/local/tmp/pa-launch-abc123.jar app_process / com.pocketagent.helper.Launch 2 com.tencent.mm/com.tencent.mm.ui.LauncherUI",
            primaryCmd,
        )

        val cloneCmd = LeaseLaunch.atmsCommand(
            displayId = 2,
            pkg = "com.tencent.mm",
            activity = "com.tencent.mm.ui.LauncherUI",
            jarPath = "/data/local/tmp/pa-launch-abc123.jar",
            userId = 999,
        )
        assertEquals("$primaryCmd 999", cloneCmd)
    }

    @Test
    fun `SingleTaskEscape finds escaped main-display task and detects self-closing takeover sub-stack`() {
        val roots = listOf(
            TaskMove.RootTask(id = 10, displayId = 0, pkg = "com.android.launcher", userId = 0),
            TaskMove.RootTask(id = 45, displayId = 0, pkg = "com.taobao.taobao", userId = 999),
            TaskMove.RootTask(id = 61, displayId = 3, pkg = "com.eg.android.AlipayGphone", userId = 0),
        )
        val escaped = SingleTaskEscape.findEscapedOnMain(roots, "com.taobao.taobao")
        assertEquals(45, escaped?.id)
        assertEquals(999, escaped?.userId)

        val pullCandidate = SingleTaskEscape.findTaskToPull(roots, "com.taobao.taobao", targetDisplayId = 3)
        assertEquals(45, pullCandidate?.id)
        assertNull(SingleTaskEscape.findTaskToPull(roots, "com.eg.android.AlipayGphone", targetDisplayId = 3))

        assertTrue(SingleTaskEscape.isTakeoverTaskGone(roots, rootTaskId = 77))
        assertEquals(false, SingleTaskEscape.isTakeoverTaskGone(roots, rootTaskId = 45))
    }

    @Test
    fun `HelperProtocol parses binder movetask and list-tasks replies`() {
        assertEquals(
            HelperProtocol.Reply.MoveTaskOk(45, 3),
            HelperProtocol.parse("MOVETASK_OK 45 3"),
        )
        assertEquals(
            HelperProtocol.Reply.MoveTaskErr("SecurityException:denied"),
            HelperProtocol.parse("MOVETASK_ERR SecurityException:denied"),
        )
        assertEquals(
            HelperProtocol.Reply.ListedTask(id = 45, displayId = 0, userId = 999, pkg = "com.tencent.mm"),
            HelperProtocol.parse("TASK id=45 display=0 user=999 pkg=com.tencent.mm"),
        )
        assertEquals(
            HelperProtocol.Reply.ListTasksEnd,
            HelperProtocol.parse("LISTTASKS_END"),
        )
    }

    @Test
    fun `OrphanReaper uses SIGKILL and waits before recounting`() {
        val ran = mutableListOf<String>()
        var sleptMs = 0L
        val remaining = OrphanReaper.reap(
            run = { cmd ->
                ran += cmd
                if (cmd.startsWith("ps ")) "0\n" else ""
            },
            settleSleepMs = 100L,
            sleep = { sleptMs += it },
        )
        assertEquals(0, remaining)
        assertTrue(ran.first().startsWith("pkill -9 -f 'app_process / com.pocketagent.helper.Main'"))
        assertEquals(100L, sleptMs)
    }

    @Test
    fun `DisplayAwake needed respects ownGroupFlag and Android 17 groupId`() {
        assertTrue(DisplayAwake.needed(0x1000, 0x1000, 2))
        assertTrue(DisplayAwake.needed(0x1000, 0x1000, null))
        assertFalse(DisplayAwake.needed(0x1000, 0x1000, 0))
        assertFalse(DisplayAwake.needed(0, 0x1000, 2))
    }

    @Test
    fun `captureBestStillPng accepts inline JPEG and skips stat fallback on below_floor`() = runBlocking {
        val jpeg = ByteArray(10_000) { 0x33 }.apply {
            this[0] = 0xFF.toByte()
            this[1] = 0xD8.toByte()
            this[size - 2] = 0xFF.toByte()
            this[size - 1] = 0xD9.toByte()
        }
        val tinyPng = ByteArray(64) { 0x11 }.apply {
            this[0] = 0x89.toByte()
            this[1] = 0x50
            this[2] = 0x4E
            this[3] = 0x47
        }
        val replies = ArrayDeque<String>()
        var fileStatCalls = 0
        var now = 1_000L
        var queuePayload: ByteArray = jpeg

        val session = AdbShellSession(
            object : AdbShell.LiveShell {
                private var greeted = false
                private var cur = ByteArray(0)
                private var off = 0

                override fun write(data: ByteArray, length: Int) {
                    val cmd = String(data, 0, length).trim()
                    if (cmd == HelperProtocol.FRAME_B64_COMMAND) {
                        val b64 = Base64.getEncoder().encodeToString(queuePayload)
                        replies.addLast("FRAMEB64_BEGIN ${queuePayload.size} 1080x2400\n")
                        b64.chunked(HelperProtocol.FRAME_B64_CHUNK_CHARS).forEach { chunk ->
                            replies.addLast("FRAMEB64_DATA $chunk\n")
                        }
                        replies.addLast("FRAMEB64_END\n")
                    }
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (off >= cur.size) {
                        val next = if (!greeted) {
                            greeted = true
                            "OK display=4 size=1080x2400 flags=97737\n"
                        } else {
                            replies.pollFirst() ?: return 0
                        }
                        cur = next.toByteArray()
                        off = 0
                    }
                    val n = minOf(cur.size - off, length)
                    cur.copyInto(buffer, offset, off, off + n)
                    off += n
                    return n
                }

                override fun close() = Unit
            },
        )
        val device = LeaseVirtualDisplayDevice(
            transport = object : ShellTransport {
                override fun exec(command: String, timeoutMs: Int): String {
                    if (command.startsWith("stat ")) fileStatCalls++
                    return ""
                }
                override fun pushFile(path: String, bytes: ByteArray, timeoutMs: Int) = Unit
                override fun readFile(path: String, timeoutMs: Int): ByteArray? = null
                override fun open(command: String, timeoutMs: Int): ShellSession = session
            },
            helperJarPath = "/data/local/tmp/pa-helper.jar",
            helperJarProvider = { ByteArray(0) },
            displaySpec = DisplaySpec(1080, 2400, 420),
            clock = { now += 20L; now },
        )
        val lease = (device.create(DebugConnectionId("c-jpeg"), DisplaySpec(1080, 2400, 420)) as DisplayCreation.Created).lease

        val jpegResult = device.captureBestStillPng(lease, timeoutMs = 2_000L)
        assertNotNull(jpegResult)
        assertArrayEquals(jpeg, jpegResult)
        assertEquals(0, fileStatCalls)

        queuePayload = tinyPng
        val belowFloorResult = device.captureBestStillPng(lease, timeoutMs = 2_000L)
        assertNull(belowFloorResult)
        assertTrue(device.lastCaptureRefusal.startsWith("below_floor"))
        assertEquals(0, fileStatCalls)
    }
}
