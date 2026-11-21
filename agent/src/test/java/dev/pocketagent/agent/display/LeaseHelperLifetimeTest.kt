package dev.pocketagent.agent.display

import dev.pocketagent.m0c.display.DebugConnectionId
import dev.pocketagent.m0c.display.DisplayCreation
import dev.pocketagent.m0c.display.DisplaySpec
import dev.pocketagent.m0c.display.LeaseVirtualDisplayDevice
import dev.pocketagent.m0c.display.ShellSession
import dev.pocketagent.m0c.display.ShellTransport
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque

/**
 * A helper that exits takes the lease with it.
 *
 * The display has no host once the helper process ends, and the platform silently moves its tasks
 * back to display 0. Nothing else reports that, so the device layer must notice and kill the lease —
 * otherwise a run keeps addressing a screen that no longer exists.
 */
class LeaseHelperLifetimeTest {

    /** A session whose liveness the test controls, like a helper that dies mid-run. */
    private class ControllableSession : ShellSession {
        val sent = mutableListOf<String>()
        val replies = ArrayDeque<String>()
        @Volatile var alive = true
        var closed = 0

        override fun sendLine(line: String) {
            sent += line
            if (line == "stop") alive = false
            if (line.startsWith("fps")) replies.addLast("FPS " + line.removePrefix("fps ").trim())
        }

        override fun readLine(timeoutMs: Int): String? = if (replies.isEmpty()) null else replies.removeFirst()

        override fun isAlive(): Boolean = alive

        override fun close() { closed++ }
    }

    private class FakeTransport(val session: ControllableSession) : ShellTransport {
        override fun exec(command: String, timeoutMs: Int): String =
            // W1c verifies a launch against what is in front **on the lease's display**, read from the
            // per-display sections of `dumpsys activity activities`. The owner's screen shows our own app; the
            // leased one (id 2, from this fake's start reply) shows the app that was launched.
            if (command.contains("dumpsys activity activities")) {
                """
                |  Display #0 (activities from top to bottom):
                |    topResumedActivity=ActivityRecord{a1 u0 dev.pocketagent.appui.proto/.MainActivity t1}
                |  Display #2 (activities from top to bottom):
                |    topResumedActivity=ActivityRecord{b2 u0 com.android.settings/com.android.settings.Settings t2}
                """.trimMargin()
            } else {
                ""
            }
        override fun pushFile(path: String, bytes: ByteArray, timeoutMs: Int) {}
        override fun readFile(path: String, timeoutMs: Int): ByteArray? = null
        override fun open(command: String, timeoutMs: Int): ShellSession {
            session.replies.addLast("OK display=2 size=1080x2400")
            return session
        }
    }

    private fun device(transport: FakeTransport) = LeaseVirtualDisplayDevice(
        transport = transport,
        helperJarPath = "/data/local/tmp/pa-helper.jar",
        helperJarProvider = { ByteArray(16) },
        displaySpec = DisplaySpec(1080, 2400, 420),
        clock = { 0L },
    )

    @Test
    fun aHelperExitKillsTheLeaseWithoutAnyoneAsking() = runBlocking {
        val session = ControllableSession()
        val device = device(FakeTransport(session))
        val created = device.create(DebugConnectionId("conn-abcdefgh"), DisplaySpec(1080, 2400, 420))
        assertTrue(created is DisplayCreation.Created)
        val lease = (created as DisplayCreation.Created).lease

        // The helper dies the way a killed process does: the stream is no longer alive.
        session.alive = false
        // The watcher polls; give it a moment to observe the change.
        val deadline = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < deadline) {
            if (runCatching { device.launch(lease, dev.pocketagent.m0c.display.LaunchComponent("com.android.settings", "com.android.settings.Settings")) }.getOrNull()
                    !is dev.pocketagent.m0c.display.DisplayLaunch.Visible
            ) {
                break
            }
            Thread.sleep(50)
        }
        val after = device.launch(lease, dev.pocketagent.m0c.display.LaunchComponent("com.android.settings", "com.android.settings.Settings"))
        assertFalse("a dead helper must make the lease unusable", after is dev.pocketagent.m0c.display.DisplayLaunch.Visible)
    }

    @Test
    fun aLiveHelperKeepsTheLeaseUsable() = runBlocking {
        val session = ControllableSession()
        val device = device(FakeTransport(session))
        val created = device.create(DebugConnectionId("conn-abcdefgh"), DisplaySpec(1080, 2400, 420))
        val lease = (created as DisplayCreation.Created).lease
        // Nothing kills it: the lease stays usable, which is what "keeps living" means here.
        Thread.sleep(600)
        assertTrue(session.isAlive())
        val launch = device.launch(lease, dev.pocketagent.m0c.display.LaunchComponent("com.android.settings", "com.android.settings.Settings"))
        assertTrue("a live helper must still be usable", launch is dev.pocketagent.m0c.display.DisplayLaunch.Visible)
    }
}
