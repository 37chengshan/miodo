package dev.pocketagent.agent.display

import dev.pocketagent.m0c.display.DebugConnectionId
import dev.pocketagent.m0c.display.DisplayCreation
import dev.pocketagent.m0c.display.DisplayFailure
import dev.pocketagent.m0c.display.DisplayLaunch
import dev.pocketagent.m0c.display.DisplaySpec
import dev.pocketagent.m0c.display.HelperProtocol
import dev.pocketagent.m0c.display.LaunchComponent
import dev.pocketagent.m0c.display.LeaseVirtualDisplayDevice
import dev.pocketagent.m0c.display.ShellSession
import dev.pocketagent.m0c.display.ShellTransport
import dev.pocketagent.m0c.display.VirtualDisplayLease
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque

/**
 * Device-layer behaviour with a fake shell: the rules that matter are lease identity, cleanup and
 * refusing to guess, none of which need a phone.
 */
class LeaseVirtualDisplayDeviceTest {

    private class FakeSession(var reply: ArrayDeque<String>) : ShellSession {
        val sent = mutableListOf<String>()
        var closed = 0
        private var alive = true

        override fun sendLine(line: String) {
            sent += line
            // Answer the commands the device sends after the start reply.
            when {
                // Inline-first capture asks for the latest PNG over stdout; a fake that only answered the file
                // command made the live-first-frame test exercise a path the product no longer takes first.
                line == HelperProtocol.FRAME_B64_COMMAND -> {
                    val png = pngOf(100)
                    reply.addLast("FRAMEB64_BEGIN ${png.size} 10x10")
                    reply.addLast("FRAMEB64_DATA " + java.util.Base64.getEncoder().encodeToString(png))
                    reply.addLast("FRAMEB64_END")
                }
                line.startsWith("frame") -> reply.addLast("FRAME /data/local/tmp/x.png 4x4")
                line == "stop" -> { reply.addLast("RELEASED"); alive = false }
                line == "streamstop" -> reply.addLast("STREAMSTOPPED")
                line == "keyframe" -> reply.addLast("KEYFRAME")
                line.startsWith("fps") -> reply.addLast("FPS " + line.removePrefix("fps ").trim())
                line == "stream" -> reply.addLast("STREAMING 41234 fps=60")
            }
        }

        override fun readLine(timeoutMs: Int): String? = if (reply.isEmpty()) null else reply.removeFirst()

        override fun isAlive(): Boolean = alive

        override fun close() { closed++ }
    }

    private class FakeTransport(
        private val startReply: String = "OK display=4 size=1080x2400",
        private val execReply: (String) -> String = { "" },
    ) : ShellTransport {
        val sessions = mutableListOf<FakeSession>()
        val execs = mutableListOf<String>()
        private val launched = mutableListOf<String>()
        val pushed = mutableMapOf<String, ByteArray>()
        var failPush = false
        /**
         * The file the helper would have written.
         *
         * A whole PNG, because the capture now refuses anything that is not one: the file is the channel the
         * picture actually arrives on, and a half-written or blank file is what a broken capture looks like.
         */
        var fileBytes: ByteArray? = pngOf(9_000)

        override fun exec(command: String, timeoutMs: Int): String {
            execs += command
            // The capture asks for the file's size before reading it; a fake that answered "" would look like
            // "the helper never wrote it".
            if (command.startsWith("stat")) {
                return (fileBytes?.size ?: 0).toString()
            }
            // W1c: a launch is verified against what is in front, so the shell has to answer the dump. The
            // default models a phone where whatever was launched did come to the front; a test that wants a
            // prompt, or another app holding the screen, overrides this.
            if (command.contains("am start")) {
                command.substringAfter("-n ", "").substringBefore('/').takeIf { it.isNotEmpty() }
                    ?.let { launched += it }
            }
            // An explicit reply wins over the modelled one: a test that wants a prompt host or another app in
            // front must be able to say so without rewriting the default.
            val explicit = execReply(command)
            if (explicit.isNotEmpty()) return explicit
            if (command.contains("dumpsys activity activities")) {
                // W1c reads the dump per display: the owner's screen (display 0) shows our own app, and the
                // leased display shows whatever was launched. Getting this wrong is what made the launch check
                // press Back on the owner's screen for every launch.
                val started = launched.lastOrNull() ?: "dev.pocketagent.m0target"
                // The leased display id comes from this fake's own start reply, so a test with another id works
                // without editing two places.
                val id = Regex("""display=(\d+)""").find(startReply)?.groupValues?.get(1) ?: "4"
                return """
                    |  Display #0 (activities from top to bottom):
                    |    topResumedActivity=ActivityRecord{a1 u0 dev.pocketagent.appui.proto/.MainActivity t1}
                    |  Display #$id (activities from top to bottom):
                    |    topResumedActivity=ActivityRecord{b2 u0 $started/$started.MainActivity t2}
                """.trimMargin()
            }
            if (command.contains("dumpsys window")) {
                val started = launched.lastOrNull() ?: "dev.pocketagent.m0target"
                return "  mCurrentFocus=Window{a1b2 u0 $started/$started.MainActivity}"
            }
            return explicit
        }

        override fun pushFile(path: String, bytes: ByteArray, timeoutMs: Int) {
            if (failPush) throw IllegalStateException("no shell")
            pushed[path] = bytes
        }

        override fun readFile(path: String, timeoutMs: Int): ByteArray? = fileBytes

        override fun open(command: String, timeoutMs: Int): ShellSession =
            FakeSession(ArrayDeque(listOf(startReply))).also { sessions += it }
    }

    private companion object {
        /** A byte array that passes the capture's "this is a whole PNG" test without being a real image. */
        fun pngOf(size: Int): ByteArray {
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
    }

    private val spec = DisplaySpec(1080, 2400, 420)
    private val conn = DebugConnectionId("conn-12345678")

    /**
     * The device under test, with a clock that moves.
     *
     * The capture waits for the picture's file to stop growing, and that wait is measured on the clock — a fixed
     * one makes "stable for 1.2 s" unreachable, which is a property of the *clock*, not of the capture. Each call
     * advances by a poll interval so the deadlines and the stability window both behave as they do on a phone.
     */
    private fun device(transport: FakeTransport): LeaseVirtualDisplayDevice {
        var now = 1_000L
        return LeaseVirtualDisplayDevice(
            transport = transport,
            helperJarPath = "/data/local/tmp/pa-helper.jar",
            helperJarProvider = { ByteArray(16) },
            displaySpec = spec,
            clock = { now += 200; now },
        )
    }

    @Test
    fun creatingALeasePushesTheHelperStartsItAndKeepsTheDisplayId() = runBlocking {
        val transport = FakeTransport()
        val created = device(transport).create(conn, spec)
        assertTrue(created is DisplayCreation.Created)
        val lease = (created as DisplayCreation.Created).lease
        assertEquals(4, lease.displayId)
        assertEquals("the helper is pushed from our own assets", 1, transport.pushed.size)
        assertEquals(1, transport.sessions.size)
    }

    @Test
    fun aHelperThatCannotPushItsJarNeverStartsADisplay() = runBlocking {
        val transport = FakeTransport().apply { failPush = true }
        val created = device(transport).create(conn, spec)
        assertTrue(created is DisplayCreation.Unavailable)
        assertEquals(DisplayFailure.DISCONNECTED, (created as DisplayCreation.Unavailable).reason)
        assertTrue("nothing may start without the helper in place", transport.sessions.isEmpty())
    }

    @Test
    fun aHelperThatDoesNotReportADisplayIsCleanedUp() = runBlocking {
        val transport = FakeTransport(startReply = "ERROR no usable createVirtualDisplay")
        val created = device(transport).create(conn, spec)
        assertTrue(created is DisplayCreation.Unavailable)
        val session = transport.sessions.single()
        assertTrue("the failed helper is asked to stop", session.sent.contains("stop"))
        assertEquals(1, session.closed)
    }

    @Test
    fun aSecondCreateWhileALeaseIsLiveIsRefused() = runBlocking {
        val transport = FakeTransport()
        val device = device(transport)
        device.create(conn, spec)
        val second = device.create(conn, spec)
        assertTrue(second is DisplayCreation.Unavailable)
        assertEquals(DisplayFailure.DISPLAY_IN_USE, (second as DisplayCreation.Unavailable).reason)
    }

    @Test
    fun launchingRefusesAMalformedComponentBeforeTouchingTheShell() = runBlocking {
        val transport = FakeTransport()
        val device = device(transport)
        val lease = (device.create(conn, spec) as DisplayCreation.Created).lease
        val before = transport.execs.size

        val shellInjection = LaunchComponent("com.example.app", "; rm -rf /data")
        assertTrue(device.launch(lease, shellInjection) is DisplayLaunch.Refused)
        val noDot = LaunchComponent("com.example", "MainActivity")
        assertTrue(device.launch(lease, noDot) is DisplayLaunch.Refused)
        assertEquals("neither may reach the shell", before, transport.execs.size)
    }

    @Test
    fun launchingUsesTheLeaseDisplayAndReportsVisible() = runBlocking {
        val transport = FakeTransport()
        val device = device(transport)
        val lease = (device.create(conn, spec) as DisplayCreation.Created).lease
        val result = device.launch(lease, LaunchComponent("com.android.settings", "com.android.settings.Settings"))
        assertTrue(result is DisplayLaunch.Visible)
        val command = transport.execs.last { it.startsWith("am start") }
        assertTrue("launch must target the leased display", command.contains("--display 4"))
        assertTrue(command.contains("-n com.android.settings/com.android.settings.Settings"))
    }

    @Test
    fun displayZeroShowingOurOwnAppDoesNotCauseABackPress() = runBlocking {
        // The review's exact case: the owner's screen (display 0) shows this app itself, the leased display shows
        // the app we launched. A whole-dump `grep -m1 mCurrentFocus` reads display 0, decides "another package is
        // in front", and the next step presses Back — on the owner's screen, for every launch.
        val transport = FakeTransport()
        val device = device(transport)
        val lease = (device.create(conn, spec) as DisplayCreation.Created).lease

        val result = device.launch(lease, LaunchComponent("com.android.settings", "com.android.settings.Settings"))

        assertTrue("the launch must be visible from the leased display", result is DisplayLaunch.Visible)
        val keys = transport.execs.filter { it.contains("keyevent") }
        assertTrue("no Back may be pressed when the app is already in front: $keys", keys.isEmpty())
    }

    @Test
    fun everyKeyPressIsScopedToTheVirtualDisplay() = runBlocking {
        // The other half of the same invariant: when a Back is needed, it must carry `-d <displayId>`, or it lands
        // on the owner's screen. A prompt host on our display is the case that produces a press.
        val transport = FakeTransport(
            execReply = { command ->
                if (command.contains("dumpsys activity")) {
                    """
                    |  Display #0 (activities from top to bottom):
                    |    topResumedActivity=ActivityRecord{a1 u0 dev.pocketagent.appui.proto/.MainActivity t1}
                    |  Display #4 (activities from top to bottom):
                    |    topResumedActivity=ActivityRecord{b2 u0 com.android.permissioncontroller/.GrantPermissions t2}
                    """.trimMargin()
                } else {
                    ""
                }
            },
        )
        val device = device(transport)
        val lease = (device.create(conn, spec) as DisplayCreation.Created).lease

        device.launch(lease, LaunchComponent("com.android.settings", "com.android.settings.Settings"))

        val keys = transport.execs.filter { it.contains("keyevent") }
        assertTrue("this case must produce at least one Back so the assertion means something: $transport", keys.isNotEmpty())
        keys.forEach { command ->
            assertTrue("a key press without -d 4 goes to the owner's screen: $command", command.contains("-d 4"))
        }
    }

    @Test
    fun aStaleLeaseCannotCloseOrLaunchOnANewerDisplay() = runBlocking {
        val transport = FakeTransport()
        val device = device(transport)
        val old = (device.create(conn, spec) as DisplayCreation.Created).lease
        device.close(old)
        // A second task can now use the same device instance and may get the same display id back.
        val new = (device.create(conn, spec) as DisplayCreation.Created).lease
        assertTrue(device.launch(old, LaunchComponent("com.android.settings", "com.android.settings.Settings")) is DisplayLaunch.Refused)
        // Closing with the old lease must not touch the new display.
        device.close(old)
        assertTrue("the new lease is still usable", device.launch(new, LaunchComponent("com.android.settings", "com.android.settings.Settings")) is DisplayLaunch.Visible)
    }

    @Test
    fun aHelperExitKillsTheLeaseAndFurtherCommands() = runBlocking {
        val transport = FakeTransport()
        val device = device(transport)
        val lease = (device.create(conn, spec) as DisplayCreation.Created).lease
        device.onHelperExited()
        assertTrue(device.launch(lease, LaunchComponent("com.android.settings", "com.android.settings.Settings")) is DisplayLaunch.Refused)
        assertNull("no picture from a dead lease", device.capturePreviewPng(lease))
        assertNull("no stream from a dead lease", device.startStream(lease, 60))
    }

    @Test
    fun closingIsIdempotentAndStopsTheHelper() = runBlocking {
        val transport = FakeTransport()
        val device = device(transport)
        val lease = (device.create(conn, spec) as DisplayCreation.Created).lease
        device.close(lease)
        device.close(lease)
        val session = transport.sessions.single()
        assertEquals("the helper is closed once", 1, session.closed)
        assertTrue(session.sent.contains("stop"))
    }

    @Test
    fun aPreviewIsOnlyReturnedWhenTheHelperAnsweredWithAFrame() = runBlocking {
        val transport = FakeTransport()
        val device = device(transport)
        val lease = (device.create(conn, spec) as DisplayCreation.Created).lease
        val png = device.capturePreviewPng(lease)
        assertNotNull(png)
        assertEquals(9_000, png!!.size)

        transport.fileBytes = null
        assertNull("a missing file is not a frame", device.capturePreviewPng(lease))
    }

    @Test
    fun theStreamPortIsOnlyAcceptedWhenTheHelperOpenedOne() = runBlocking {
        val transport = FakeTransport()
        val device = device(transport)
        val lease = (device.create(conn, spec) as DisplayCreation.Created).lease
        assertEquals(41234, device.startStream(lease, 60))
        assertEquals(30, device.setStreamFps(lease, 30))
        assertFalse(transport.sessions.isEmpty())
    }

    @Test
    fun keyFrameRequestSkipsAStaleCaptureReply() = runBlocking {
        val transport = FakeTransport()
        val device = device(transport)
        val lease = (device.create(conn, spec) as DisplayCreation.Created).lease
        val session = transport.sessions.single()
        // A still capture answers on the shared stdout with a FRAME line; it must not be read as the keyframe ack.
        session.reply.addLast("FRAME /data/local/tmp/x.png 4x4")
        assertTrue(device.requestKeyFrame(lease))
        assertTrue(session.sent.contains("keyframe"))
        assertTrue("the stop command is sent without waiting for an ack", device.sendStreamStop(lease))
        assertTrue(session.sent.contains("streamstop"))
    }

    @Test
    fun theLiveFirstFrameAcceptsASmallBlankPng() = runBlocking {
        // M01c: the first still of a just-created display is often a small blank PNG. The OCR path's 8 KiB floor
        // treats that as "not drawn yet"; the live capture accepts any whole PNG and shows the empty display.
        val transport = FakeTransport().apply { fileBytes = pngOf(100) }
        val device = device(transport)
        val lease = (device.create(conn, spec) as DisplayCreation.Created).lease
        val live = device.captureAnyPng(lease, timeoutMs = 2_000)
        assertNotNull("a small whole PNG is a valid first picture", live)
        assertEquals(100, live!!.size)
    }
}
