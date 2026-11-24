package dev.pocketagent.agent.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * The one escape mechanism, against a real device's own listing and its own `move-stack`.
 *
 * Opt-in (`-Dpa.real.adb=<serial> -Dpa.real.display=<id>`): the unit suite must not need an emulator. With it, this
 * uses `cmd activity stack list` and `am display move-stack` for real, so "the guard reads what the platform prints,
 * and the move it asks for is the move the platform obeys" is measured rather than assumed.
 *
 * It drives [EscapedApp] itself — the object `DisplayRun` wires into `watchForEscape` — not a second guard. There is
 * one budget in the product, so there is one here.
 */
class RealEscapeRoundTripTest {

    private val serial = System.getProperty("pa.real.adb")?.takeIf { it.isNotBlank() }
    private val display = System.getProperty("pa.real.display")?.toIntOrNull()

    private fun shell(command: String): String =
        runCatching {
            val p = ProcessBuilder(
                (System.getenv("HOME") ?: "") + "/Library/Android/sdk/platform-tools/adb",
                "-s", serial!!, "shell", command,
            ).redirectErrorStream(true).start()
            p.inputStream.bufferedReader().readText().also { p.waitFor() }
        }.getOrDefault("")

    @Test
    fun theGuardsJudgementOfTheRealListingPullsTheRealTaskBack() {
        assumeTrue("opt-in: -Dpa.real.adb=<serial> -Dpa.real.display=<id>", serial != null && display != null)
        val listing = shell("cmd activity stack list")
        assertTrue("the device answered", listing.contains("RootTask id="))
        val roots = dev.pocketagent.m0c.display.TaskMove.rootTasks(listing)
        val target = roots.lastOrNull { it.displayId == 0 && it.pkg != null } ?: return

        // The run owns `display`; its app is on display 0, which is the escape this whole file is about.
        val logs = mutableListOf<String>()
        val guard = EscapedApp(
            pkg = target.pkg!!,
            ownDisplay = display!!,
            log = { logs += it },
        )
        val verdict = guard.judge(listing)
        assertTrue("the run's app is on the owner's display — got $verdict", verdict is EscapedApp.Verdict.PullBack)
        val pull = verdict as EscapedApp.Verdict.PullBack
        assertEquals("addressed at the task the platform printed", target.id, pull.taskId)
        assertTrue("the attempt is in the log: $logs", logs.first().startsWith("vd-escape pkg=${target.pkg} attempt=1"))

        // Put it on the run's display, then escape it, then let the same guard judge again: that is the round trip the
        // product performs (its caller runs the move; the guard only names the task).
        shell("am display move-stack " + pull.taskId + " " + display)
        assertTrue("the task reached the run's display", shell("cmd activity stack list")
            .let { dev.pocketagent.m0c.display.TaskMove.rootTasks(it).any { t -> t.id == pull.taskId && t.displayId == display } })
        shell("am display move-stack " + pull.taskId + " 0")
        val afterEscape = shell("cmd activity stack list")
        assertTrue("it escaped back to the owner", dev.pocketagent.m0c.display.TaskMove.rootTasks(afterEscape)
            .any { t -> t.id == pull.taskId && t.displayId == 0 })

        val second = guard.judge(afterEscape)
        assertTrue("the same guard pulls again, spending attempt 2 — got $second", second is EscapedApp.Verdict.PullBack)
        assertEquals(2, guard.attempts)

        // The cap: a third judgement is the handback, and the caller's EscapePolicy decides from there.
        guard.judge(afterEscape)
        assertEquals(EscapedApp.Verdict.GaveUp, guard.judge(afterEscape))
        println("REAL guard pkg=" + target.pkg + " task=" + pull.taskId + " attempts=" + guard.attempts + " log=" + logs)
    }
}
