package dev.pocketagent.m0c

import dev.pocketagent.contracts.Stage
import dev.pocketagent.contracts.json.stringOrNull
import dev.pocketagent.engine.TaskState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory

/** Runs every scenario in loop/specs/T5-scenarios.json and asserts the oracle. */
class ScenarioOracleTest {
    @TestFactory
    fun allOracleScenarios(): List<DynamicTest> {
        val scenarios = OracleSpec.scenarios()
        assertTrue(scenarios.isNotEmpty(), "oracle contains no scenarios")
        return scenarios.map { spec ->
            val id = spec.stringOrNull("id") ?: error("scenario without id")
            DynamicTest.dynamicTest(id) {
                ScenarioAssertions.assertScenario(spec, ScenarioScripts.run(id))
            }
        }
    }

    @Test
    fun g15bReconcileCannotVerifyHandsOff() {
        val result = ScenarioScripts.run("G15b-reconcile-unverifiable")
        assertEquals(1, result.dispatches, "recovery must not dispatch a second time")
        assertTrue(Stage.DISPATCHED in result.stages)
        assertTrue(Stage.NEEDS_RECONCILE in result.stages)
        assertTrue(Stage.HANDOFF in result.stages)
        assertFalse(Stage.COMPLETED in result.stages)
        assertEquals(TaskState.NEEDS_OWNER, result.finalState)
    }

    @Test
    fun g14RecoveryNeverDispatches() {
        val result = ScenarioScripts.run("G14-crash-after-authorized")
        assertEquals(0, result.dispatches, "authorized-but-not-dispatched must not dispatch after recovery")
        assertTrue(Stage.AUTHORIZED in result.stages)
        assertTrue(Stage.NEEDS_RECONCILE in result.stages)
        assertFalse(Stage.DISPATCHED in result.stages)
    }
}

