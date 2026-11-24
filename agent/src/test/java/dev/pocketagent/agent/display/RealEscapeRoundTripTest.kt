package dev.pocketagent.agent.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * The escape guard against a real device's own listing and its own `move-stack`.
 *
 * Opt-in (`PA_REAL_ADB=1`): a unit test suite must not need an emulator. When it is set, the test uses
 * `cmd activity stack list` and `am display move-stack` through adb for real, so the round trip is the platform's
 * answer rather than a fixture's. What it proves that `EscapedAppTest` cannot: the listing shape the platform emits is
 * the shape the guard reads, and the move it asks for is the move the platform obeys.
 */
class RealEscapeRoundTripTest {

    // A Gradle test JVM does not inherit the shell's environment, so the opt-in is a system property:
    //   ./gradlew :agent:testDebugUnitTest --tests '*RealEscapeRoundTripTest*' -Dpa.real.adb=emulator-5554
    private val serial = System.getProperty("pa.real.adb")?.takeIf { it.isNotBlank() }

    private fun shell(command: String): String =
        runCatching {
            val p = ProcessBuilder(
                (System.getenv("HOME") ?: "") + "/Library/Android/sdk/platform-tools/adb", "-s", serial!!, "shell", command,
            ).redirectErrorStream(true).start()
            p.inputStream.bufferedReader().readText().also { p.waitFor() }
        }.getOrDefault("")

    @Test
    fun theGuardReadsThePlatformsListingAndItsMoveLands() {
        assumeTrue("opt-in: set PA_REAL_ADB=<serial>", serial != null)
        val listing = shell("cmd activity stack list")
        assertTrue("the device answered", listing.contains("RootTask id="))
        val roots = dev.pocketagent.m0c.display.TaskMove.rootTasks(listing)
        println("REAL roots=" + roots)
        assertTrue("it parsed into roots", roots.isNotEmpty())

        // A run's app has its own root whose child rows carry its package (the 147/147 shape, measured).
        val target = roots.lastOrNull { it.displayId == 0 && it.pkg != null } ?: return

        // The guard's own judgement of the platform's own listing: a task of this package on display 0 while the
        // run owns display 99 is an escape, addressed at the id the platform printed.
        val escaped = EscapedApp(pkg = target.pkg!!, ownDisplay = 99)
        val verdict = escaped.judge(listing)
        assertTrue("the run's app is on the owner's display — got " + verdict, verdict is EscapedApp.Verdict.PullBack)
        val pull = (verdict as EscapedApp.Verdict.PullBack)
        assertEquals("addressed at the task the platform printed", target.id, pull.taskId)

        // Somewhere real to go, so "it moved" is a change and not the status quo. The agent's display is named by
        // the caller (`-Dpa.real.display=<id>`), because a listing of the owner's screen alone cannot name one: it
        // is the helper's display, created next to this test, that a move has to be proven against.
        val other = System.getProperty("pa.real.display")?.toIntOrNull() ?: return
        println("REAL serial=" + serial + " pkg=" + target.pkg + " task=" + pull.taskId + " to=" + other)

        // There: the platform must accept it and the fresh listing must agree — the verification the guard uses.
        val movedOut = shell("am display move-stack " + pull.taskId + " " + other)
        val outListing = shell("cmd activity stack list")
        val there = dev.pocketagent.m0c.display.TaskMove.rootTasks(outListing)
            .any { it.id == pull.taskId && it.displayId == other }
        println("REAL out=" + movedOut.trim() + " onOther=" + there)
        assertTrue("the task reached the other display", there)

        // And back to the owner's screen, which is the direction the escape guard performs.
        val movedBack = shell("am display move-stack " + pull.taskId + " 0")
        val backListing = shell("cmd activity stack list")
        val back = dev.pocketagent.m0c.display.TaskMove.rootTasks(backListing)
            .any { it.id == pull.taskId && it.displayId == 0 }
        println("REAL back=" + movedBack.trim() + " onMain=" + back)
        assertTrue("the task came back to display 0", back)

        // A run that owns display 0 is never pulled: ownDisplay == main is Fine by rule.
        assertEquals(EscapedApp.Verdict.Fine, EscapedApp(pkg = target.pkg!!, ownDisplay = 0).judge(backListing))
    }
}
