package dev.pocketagent.m0c

import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Stage
import dev.pocketagent.contracts.json.stringOrNull
import dev.pocketagent.engine.Mutations
import dev.pocketagent.engine.TaskState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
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

    /**
     * Single-APK shape: the inbox activity lives in our own package. `coHostedTarget` makes only
     * that package a legitimate target; the capsule/approval windows are still refused, and the
     * default config keeps refusing everything in our own package (G12).
     */
    @Test
    fun coHostedTargetIsOptInAndStillRefusesOurOverlay() {
        val strict = ScenarioWorld("cohosted-strict")
        assertEquals("own_ui", strict.refusedReason(strict.ownUiRequest()))
        // Default (two-APK / production) shape: an APPLICATION window in our own package is
        // still our own UI and must be refused, not approved.
        val ownPkgApp = strict.sendTap(actionId = "a-strict-own-pkg")
            .copy(target = strict.sendTap(actionId = "a-strict-own-pkg").target.copy(pkg = OWN_PKG))
        assertEquals("own_ui", strict.refusedReason(ownPkgApp))

        val bundled = ScenarioWorld("cohosted-bundled").apply {
            useConfig(ownPackage = TARGET_PKG, coHostedTarget = true)
        }
        // Our capsule lives in an overlay window: never a target, even when the target package
        // and our own package are the same.
        assertEquals("own_ui", bundled.refusedReason(bundled.ownUiRequest()))
        // The co-hosted application window is reachable: the gate no longer refuses it as own UI,
        // so the request proceeds into the approval path instead of being rejected outright.
        assertNotEquals(
            "own_ui",
            bundled.refusedReason(bundled.sendTap(actionId = "a-bundled", expectedBody = DEFAULT_BODY)),
            "the co-hosted target must not be refused as own UI",
        )
    }

    /**
     * An observation that still contains our own windows/elements must never be acted on: the
     * approval could otherwise describe a screen the owner is not looking at.
     */
    @Test
    fun observationWithOwnUiIsRejected() {
        val ownElement = Element(
            ref = "allow",
            role = ElementRole.BUTTON,
            label = "允许",
            value = null,
            pkg = OWN_PKG,
            windowId = 20,
            bounds = Bounds(0, 0, 100, 100),
        )
        for (mutations in listOf(Mutations(), Mutations(unknownSemanticsAsSafe = true))) {
            val world = ScenarioWorld("own-ui-observation-$mutations", mutations)
            world.current = world.inboxObservation(extraElements = listOf(ownElement))
            val flow = world.engine.submit(world.sendTap(actionId = "a-own-ui-obs"))
            assertEquals(
                TaskState.HANDOFF,
                flow.state,
                "an observation carrying our own UI must be handed off",
            )
            assertEquals(
                "observation_contains_own_ui",
                flow.action.reason,
                "the owner must be told why nothing was dispatched",
            )
            assertEquals(0, world.inputBackend.requests.size, "nothing may reach the target")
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

