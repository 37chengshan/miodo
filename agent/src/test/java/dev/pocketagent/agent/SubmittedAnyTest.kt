package dev.pocketagent.agent

import dev.pocketagent.contracts.ActionStatus
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * b17 item 1: the flag a staged task uses to decide "may this stage be replayed?" must mean **may this stage have
 * had an effect**, not "did we call submit".
 *
 * Both directions were wrong and dangerous: `NOT_DISPATCHED` counted (a gate refusal made a stage look unreplayable
 * for free), and a real `open_app` launch did not count at all (it never goes through `submit`, so a stage that only
 * opened an app looked untouched and could be run again).
 */
class SubmittedAnyTest {

    @Test
    fun aRefusedActionNeverHadAnEffect() {
        assertFalse(
            "NOT_DISPATCHED never touched the phone",
            DisplayRun.mayHaveHadAnEffect(ActionStatus.NOT_DISPATCHED),
        )
    }

    @Test
    fun everyDispatchedOrUncertainStatusCounts() {
        // Everything else may have changed the phone: completed, dispatched, and the one whose outcome is unknown.
        for (status in ActionStatus.entries.filter { it != ActionStatus.NOT_DISPATCHED }) {
            assertTrue("$status may have had an effect", DisplayRun.mayHaveHadAnEffect(status))
        }
    }

    @Test
    fun aLaunchCountsEvenWithoutSubmit() {
        // The other half, on the run's own latch: `open_app` starts an app without calling `submit` at all.
        val run = dev.pocketagent.agent.DisplayRun::class.java
        val methods = run.declaredMethods.map { it.name }
        assertTrue("the run can record a launch: $methods", "noteLaunched" in methods)
        val source = java.io.File("src/main/java/dev/pocketagent/agent/DisplayRun.kt").readText()
        assertTrue(
            "and a launch sets the same flag a submit does",
            "fun noteLaunched() {\n        submittedAny = true" in source,
        )
    }

    @Test
    fun theSessionOrsTheLaunchIntoTheStagesEffect() {
        // The staged path reads both facts: the loop's own submissions and the session's launches.
        val session = java.io.File("src/main/java/dev/pocketagent/agent/EngineSession.kt").readText()
        assertTrue(
            "a stage's effect includes a launch",
            "dispatched = run.submittedAny || openAppLaunchedThisRun" in session,
        )
    }

    @Test
    fun anExceptionIsFailClosed() {
        // A submit that threw may still have reached the input layer, so it counts before it is rethrown.
        val source = java.io.File("src/main/java/dev/pocketagent/agent/DisplayRun.kt").readText()
        val submit = source.substringAfter("val result = try {").substringBefore("if (mayHaveHadAnEffect")
        assertTrue("a throwing submit counts: $submit", "submittedAny = true" in submit)
    }
}
