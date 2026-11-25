package dev.pocketagent.agent.display

import dev.pocketagent.m0c.display.DebugConnectionId
import dev.pocketagent.m0c.display.DisplayCreation
import dev.pocketagent.m0c.display.DisplayFailure
import dev.pocketagent.m0c.display.DisplayLaunch
import dev.pocketagent.m0c.display.DisplayMode
import dev.pocketagent.m0c.display.DisplaySpec
import dev.pocketagent.m0c.display.DisplayTaskMove
import dev.pocketagent.m0c.display.HelperProtocol
import dev.pocketagent.m0c.display.LaunchComponent
import dev.pocketagent.m0c.display.LeaseVirtualDisplayDevice
import dev.pocketagent.m0c.display.OrphanReaper
import dev.pocketagent.m0c.display.ShellSession
import dev.pocketagent.m0c.display.ShellTransport
import dev.pocketagent.m0c.display.TaskDisplay
import dev.pocketagent.m0c.display.TaskDisplayStart
import dev.pocketagent.m0c.display.TaskMoveDirection
import dev.pocketagent.m0c.display.VirtualDisplayDevice
import dev.pocketagent.m0c.display.VirtualDisplayLease
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque

/**
 * What stops one dead task from owning the next one's screen.
 *
 * The gap this closes: a helper now waits out a closed stdin instead of exiting (that was the fix for
 * "the helper said nothing"), so when the *app* is killed, nothing sends `stop` and the display plus
 * its helper stay up. Two defences, each tested here on its own:
 *
 *  - the helper writes a line a second, and treats a failed write as "my owner is gone" — the app's
 *    death breaks the shell connection, so the next heartbeat fails;
 *  - a task clears leftovers before it creates anything, because it needs the slot and nothing else
 *    will ever end the old helper.
 */
class HelperOrphanTest {

    @Test
    fun theHeartbeatIsALineTheProtocolUnderstandsAndOthersCanSkip() {
        assertEquals(HelperProtocol.Reply.Heartbeat(7), HelperProtocol.parse("HB 7"))
        assertEquals(HelperProtocol.Reply.Heartbeat(12), HelperProtocol.parse("  HB 12 \n"))
        // A malformed heartbeat must not be read as "the helper said something useful".
        assertTrue(HelperProtocol.parse("HB") is HelperProtocol.Reply.Failed)
        assertTrue(HelperProtocol.parse("HB x") is HelperProtocol.Reply.Failed)
        assertTrue(HelperProtocol.parse("HB 0") is HelperProtocol.Reply.Failed)
    }

    /** A shell that answers the reaper's two commands. */
    private class ReapShell(var remaining: Int) : ShellTransport {
        val ran = mutableListOf<String>()
        override fun exec(command: String, timeoutMs: Int): String {
            ran += command
            return if (command.startsWith("ps ")) "$remaining\n" else ""
        }
        override fun pushFile(path: String, bytes: ByteArray, timeoutMs: Int) = Unit
        override fun readFile(path: String, timeoutMs: Int): ByteArray? = null
        override fun open(command: String, timeoutMs: Int): ShellSession = error("not used")
    }

    @Test
    fun theReaperKillsOnlyOurOwnHelperAndReportsWhatIsLeft() {
        val shell = ReapShell(remaining = 0)
        assertEquals(0, OrphanReaper.reap { command -> shell.exec(command, 5_000) })
        val kill = shell.ran.first { it.startsWith("pkill") }
        assertTrue("the match must be the helper's own entry point", kill.contains("com.pocketagent.helper.Main"))
        assertTrue("and it must be anchored on app_process, or it matches our own shell", kill.contains("app_process /"))
        assertTrue("a missing process is not a failure", kill.contains("|| true"))
        assertTrue("and the count is read back", shell.ran.any { it.startsWith("ps ") })
    }

    @Test
    fun theCountItselfDoesNotMatchTheCountingProcess() {
        // On a device with nothing left, this reported "2 remaining": `ps | grep -c` counts the grep and
        // the sh whose argument text contains the pattern. The bracket is the whole fix, and without a
        // test it comes back the first time someone "simplifies" the string.
        val count = OrphanReaper.commands().last()
        assertTrue("the pattern must not match its own command line: $count", count.contains("[c]om.pocketagent.helper.Main"))
    }

    @Test
    fun aHelperThatSurvivedTheKillIsReported() {
        // pkill refused (a stuck process in uninterruptible sleep): the caller must see a number, not
        // assume success. This is what the e2e record carries into the report.
        assertEquals(2, OrphanReaper.reap { command -> if (command.startsWith("ps ")) "2\n" else "" })
    }

    @Test
    fun aShellThatCannotAnswerIsNotACrash() {
        val reaped = OrphanReaper.reap { throw IllegalStateException("shell closed") }
        assertEquals("an unmeasurable cleanup is not reported clean, and never throws", -1, reaped)
    }

    @Test
    fun onlyOurLeaseDisplaysAreOurs() {
        assertTrue(OrphanReaper.isOurDisplay("pa-lease-lease-task-dis-1"))
        assertTrue(OrphanReaper.isOurDisplay("pa-lease-abc"))
        assertFalse("the phone's own screen is never ours", OrphanReaper.isOurDisplay("Built-in Screen"))
        assertFalse(OrphanReaper.isOurDisplay("virtual:com.android.shell:whatever"))
    }

    private val spec = DisplaySpec(1080, 2400, 420)
    private val conn = DebugConnectionId("conn-12345678")

    private class Device : VirtualDisplayDevice {
        var created = 0
        override suspend fun create(connection: DebugConnectionId, spec: DisplaySpec): DisplayCreation {
            created++
            return DisplayCreation.Created(VirtualDisplayLease(9, "lease-9", connection))
        }
        override suspend fun launch(lease: VirtualDisplayLease, component: LaunchComponent): DisplayLaunch =
            DisplayLaunch.Visible(null)
        override suspend fun moveTask(
            lease: VirtualDisplayLease,
            task: dev.pocketagent.m0c.display.DisplayAppTask,
            direction: TaskMoveDirection,
        ): DisplayTaskMove = DisplayTaskMove.Refused
        override suspend fun capturePreviewPng(lease: VirtualDisplayLease): ByteArray? = null
        override suspend fun close(lease: VirtualDisplayLease) = Unit
    }

    private fun display(reaped: MutableList<String>, fail: Boolean = false) = TaskDisplay(
        mode = DisplayMode.Auto,
        armTransport = { true },
        currentTransport = { ReapShell(0) },
        newDevice = { Device() },
        register = { _, _, _ -> true },
        unregister = { _, _ -> },
        spec = spec,
        reap = { if (fail) throw IllegalStateException("no shell") else reaped += "reaped" },
    )

    @Test
    fun aTaskClearsLeftoversBeforeItCreatesItsOwnDisplay() = runBlocking {
        val order = mutableListOf<String>()
        val reaped = mutableListOf<String>()
        val device = Device()
        val display = TaskDisplay(
            mode = DisplayMode.Auto,
            armTransport = { true },
            currentTransport = { ReapShell(0) },
            newDevice = { order += "device"; device },
            register = { _, _, _ -> true },
            unregister = { _, _ -> },
            spec = spec,
            reap = { reaped += "reap"; order += "reap" },
        )
        val started = display.start()
        assertTrue(started is TaskDisplayStart.OnVirtual)
        assertEquals("the cleanup happens first", listOf("reap", "device"), order)
        assertEquals(1, device.created)
        assertEquals(listOf("reap"), reaped)
    }

    @Test
    fun aCleanupThatFailsDoesNotStopTheTask() = runBlocking {
        val reaped = mutableListOf<String>()
        val started = display(reaped, fail = true).start()
        assertTrue("a reaper failure must never be why a task does not run", started is TaskDisplayStart.OnVirtual)
    }

    @Test
    fun foregroundNeverReapsBecauseItCreatesNothing() = runBlocking {
        var reaped = 0
        val display = TaskDisplay(
            mode = DisplayMode.Foreground,
            armTransport = { true },
            currentTransport = { ReapShell(0) },
            newDevice = { Device() },
            register = { _, _, _ -> true },
            unregister = { _, _ -> },
            spec = spec,
            reap = { reaped++ },
        )
        assertTrue(display.start() is TaskDisplayStart.OnMain)
        assertEquals("no display is created, so there is nothing to make room for", 0, reaped)
    }

    @Test
    fun aHeartbeatIsNeverMistakenForTheAnswerToACommand() = runBlocking {
        // The reader must skip HB lines: a `frame` answered by a heartbeat would look like an empty
        // frame, and a `stop` answered by one would make the teardown wait out its whole timeout.
        val transport = object : ShellTransport {
            override fun exec(command: String, timeoutMs: Int): String = ""
            override fun pushFile(path: String, bytes: ByteArray, timeoutMs: Int) = Unit
            override fun readFile(path: String, timeoutMs: Int): ByteArray? = null
            override fun open(command: String, timeoutMs: Int): ShellSession = object : ShellSession {
                private val lines = ArrayDeque(listOf("HB 4", "HB 4", "OK display=4 size=1080x2400", "HB 4"))
                override fun sendLine(line: String) = Unit
                override fun readLine(timeoutMs: Int): String? = if (lines.isEmpty()) null else lines.removeFirst()
                override fun isAlive(): Boolean = true
                override fun close() = Unit
            }
        }
        val device = LeaseVirtualDisplayDevice(
            transport = transport,
            helperJarPath = "/data/local/tmp/pa-helper.jar",
            helperJarProvider = { ByteArray(16) },
            displaySpec = spec,
            clock = { 1_000L },
        )
        val created = device.create(conn, spec)
        assertTrue("the ready line is behind two heartbeats", created is DisplayCreation.Created)
        assertEquals(4, (created as DisplayCreation.Created).lease.displayId)
    }

    @Test
    fun aStartupNoteIsNotMistakenForAReply() = runBlocking {
        // The regression this pins: a "NOTE destroy_content_on_removal=1" line arrived first, was
        // parsed as an unknown reply, and a working helper was reported as HELPER_UNSUPPORTED.
        val transport = object : ShellTransport {
            override fun exec(command: String, timeoutMs: Int): String = ""
            override fun pushFile(path: String, bytes: ByteArray, timeoutMs: Int) = Unit
            override fun readFile(path: String, timeoutMs: Int): ByteArray? = null
            override fun open(command: String, timeoutMs: Int): ShellSession = object : ShellSession {
                private val lines = ArrayDeque(
                    listOf(
                        "NOTE destroy_content_on_removal=1 flags=65793",
                        "NOTE steal_top_focus_disabled unavailable: x",
                        "OK display=6 size=1080x2400",
                        "HB 6",
                    ),
                )
                override fun sendLine(line: String) = Unit
                override fun readLine(timeoutMs: Int): String? =
                    if (lines.isEmpty()) null else lines.removeFirst()
                override fun isAlive(): Boolean = true
                override fun close() = Unit
            }
        }
        val device = LeaseVirtualDisplayDevice(
            transport = transport,
            helperJarPath = "/data/local/tmp/pa-helper.jar",
            helperJarProvider = { ByteArray(16) },
            displaySpec = spec,
            clock = { 1_000L },
        )
        val created = device.create(conn, spec)
        assertTrue("startup notes must be skipped, not answered", created is DisplayCreation.Created)
        assertEquals(6, (created as DisplayCreation.Created).lease.displayId)
    }

    @Test
    fun aDisplayFailureIsStillReportedWhenNoReplyEverComes() = runBlocking {
        val transport = object : ShellTransport {
            override fun exec(command: String, timeoutMs: Int): String = ""
            override fun pushFile(path: String, bytes: ByteArray, timeoutMs: Int) = Unit
            override fun readFile(path: String, timeoutMs: Int): ByteArray? = null
            override fun open(command: String, timeoutMs: Int): ShellSession = object : ShellSession {
                override fun sendLine(line: String) = Unit
                override fun readLine(timeoutMs: Int): String? = "HB 4" // only heartbeats, forever
                override fun isAlive(): Boolean = true
                override fun close() = Unit
            }
        }
        var now = 0L
        val device = LeaseVirtualDisplayDevice(
            transport = transport,
            helperJarPath = "/data/local/tmp/pa-helper.jar",
            helperJarProvider = { ByteArray(16) },
            displaySpec = spec,
            clock = { now += 300; now },
        )
        val created = device.create(conn, spec)
        assertTrue("heartbeats alone never mean the display exists", created is DisplayCreation.Unavailable)
        assertEquals(DisplayFailure.DISCONNECTED, (created as DisplayCreation.Unavailable).reason)
    }
}
