package dev.pocketagent.agent.trigger

import dev.pocketagent.trigger.TriggerDefinition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TOOLS-1124 §3: a due plan reaches the session with the app it was saved with.
 *
 * The failure this pins is quiet by construction: a plan that names an app and a run that opens a different one look
 * identical in the ledger, and the mistake only shows up as "it did the thing in the wrong app" hours later.
 */
class PlanDispatchTest {

    private class RecordingHost(
        private val answer: Boolean = true,
    ) : TriggerHost {
        val calls = mutableListOf<Triple<String, String?, String?>>()
        override fun isIdle() = true
        override fun startScheduled(goal: String, windowKey: String, checkGoal: String?): Boolean {
            calls += Triple(goal, windowKey, checkGoal)
            return answer
        }
        override fun deliverReminder(text: String, windowKey: String) = Unit
    }

    /** A host that can put the app on its own display: this is what EngineSession will become. */
    private class AppAwareHost(private val answer: Boolean = true) : TriggerHost {
        data class Call(val goal: String, val windowKey: String, val checkGoal: String?, val targetPkg: String?)
        val calls = mutableListOf<Call>()
        override fun isIdle() = true
        override fun startScheduled(goal: String, windowKey: String, checkGoal: String?) = false
        override fun startScheduledFor(goal: String, windowKey: String, checkGoal: String?, targetPkg: String?): Boolean {
            calls += Call(goal, windowKey, checkGoal, targetPkg)
            return answer
        }
        override fun deliverReminder(text: String, windowKey: String) = Unit
    }

    private fun plan(targetPkg: String? = null) = TriggerDefinition(
        id = "p1", threadId = "device", goal = "check the order", nextAtMs = 1_000L, targetPkg = targetPkg,
    )

    @Test
    fun aHostThatCannotOpenAnAppStillGetsTheRun() {
        val host = RecordingHost()

        val started = host.startPlanned(plan("com.tencent.mm"), "win-1", checkGoal = null)

        assertTrue(started)
        // The old three-argument call, unchanged: the seam must not turn "cannot open an app" into "did not run".
        assertEquals(listOf(Triple("check the order", "win-1", null)), host.calls)
    }

    @Test
    fun aHostThatCanOpenAnAppIsToldWhichOne() {
        val host = AppAwareHost()

        host.startPlanned(plan("com.tencent.mm"), "win-1", checkGoal = null)

        assertEquals("com.tencent.mm", host.calls.single().targetPkg)
        assertEquals("check the order", host.calls.single().goal)
    }

    @Test
    fun aPlanWithNoAppPassesNullNotAnEmptyString() {
        val host = AppAwareHost()

        host.startPlanned(plan(null), "win-1", checkGoal = null)

        assertNull(host.calls.single().targetPkg)
    }

    @Test
    fun aCheckRunCarriesItsOwnGoalAndThePlansApp() {
        // A check runs read-only text and then the action runs the goal; both belong to the same app.
        val host = AppAwareHost()

        host.startPlanned(plan("notion.id"), "win-2", checkGoal = "is the price below 500")

        assertEquals("is the price below 500", host.calls.single().checkGoal)
        assertEquals("notion.id", host.calls.single().targetPkg)
    }

    @Test
    fun aRefusedRunIsReportedAsRefusedRatherThanSwallowed() {
        // TriggerRuntime turns false into a Failed window; a seam that always answered true would retire a plan whose
        // run never started, and the owner would see "done" for a task nothing did.
        assertTrue(!AppAwareHost(answer = false).startPlanned(plan("com.tencent.mm"), "win", null))
    }
}
