package dev.pocketagent.m0c

import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.EffectDigests
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Stage
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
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

    private val inboxComponent = "$TARGET_PKG/.inbox.InboxActivity"
    private val mainActivity = "$TARGET_PKG/.MainActivity"

    /**
     * Whitelist, not a blacklist: inside our own package only the whitelisted inbox activity is a
     * legitimate target. Every other own window — chat, settings, capsule — is own UI.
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
        // Naming an activity does not help while no whitelist is configured.
        val namedButStrict = strict.sendTapInActivity(inboxComponent, actionId = "a-strict-named")
        assertEquals("own_ui", strict.refusedReason(namedButStrict))

        val bundled = ScenarioWorld("cohosted-bundled").apply {
            useConfig(ownPackage = TARGET_PKG, targetActivity = inboxComponent)
        }
        // Our capsule lives in an overlay window: never a target, even when the target package
        // and our own package are the same.
        assertEquals("own_ui", bundled.refusedReason(bundled.ownUiRequest()))
        // A different own activity is not in the whitelist.
        assertEquals(
            "own_ui",
            bundled.refusedReason(bundled.sendTapInActivity(mainActivity, actionId = "a-main")),
        )
        // Requests that do not name the whitelisted activity are refused too.
        assertEquals(
            "own_ui",
            bundled.refusedReason(bundled.sendTap(actionId = "a-no-activity", expectedBody = DEFAULT_BODY)),
        )
        // Only the inbox activity itself may proceed into the approval path.
        assertNotEquals(
            "own_ui",
            bundled.refusedReason(
                bundled.sendTapInActivity(inboxComponent, actionId = "a-inbox")
                    .copy(expectedEffect = EffectDigests.compute(DEFAULT_RECIPIENT, DEFAULT_BODY)),
            ),
            "the whitelisted inbox activity must not be refused as own UI",
        )
    }

    /**
     * ① 喵办自己的 MainActivity 在前台 → 拒绝. The observation names our own package with an activity
     * that is not the whitelisted one, so no action may be planned against it.
     */
    @Test
    fun ownChatActivityForegroundIsRejected() {
        val world = ScenarioWorld("main-activity-foreground").apply {
            useConfig(ownPackage = TARGET_PKG, targetActivity = inboxComponent)
        }
        world.current = world.inboxObservation(
            foregroundPkg = TARGET_PKG,
            foregroundActivity = mainActivity,
            foregroundWindowId = 10,
        )
        // The request names the whitelisted inbox activity, so the gate itself is satisfied;
        // the refusal must come from the observation rule.
        val flow = world.engine.submit(
            world.sendTapInActivity(inboxComponent, actionId = "a-main-fg")
                .copy(expectedEffect = EffectDigests.compute(DEFAULT_RECIPIENT, DEFAULT_BODY)),
        )
        assertEquals(TaskState.HANDOFF, flow.state)
        assertEquals("observation_contains_own_ui", flow.action.reason)
        assertEquals(0, world.inputBackend.requests.size, "nothing may be dispatched to our chat UI")
    }

    /**
     * ② inbox 前台但审批 overlay 也在 → 拒绝. A whitelisted inbox window does not excuse a
     * second own window in the same snapshot.
     */
    @Test
    fun inboxForegroundWithOurOverlayIsRejected() {
        for (overlayType in listOf(WindowType.ACCESSIBILITY_OVERLAY, WindowType.SYSTEM)) {
            val world = ScenarioWorld("inbox-plus-own-overlay-$overlayType").apply {
                useConfig(ownPackage = TARGET_PKG, targetActivity = inboxComponent)
            }
            world.current = world.inboxObservation(
                foregroundPkg = TARGET_PKG,
                foregroundActivity = inboxComponent,
                foregroundWindowId = 10,
                extraWindows = listOf(
                    Window(TARGET_PKG, overlayType, ownedByUs = true, activity = null, windowId = 20),
                ),
                extraElements = listOf(
                    Element(
                        ref = "capsule-allow",
                        role = ElementRole.BUTTON,
                        label = "允许",
                        value = null,
                        pkg = TARGET_PKG,
                        windowId = 20,
                        bounds = Bounds(0, 0, 100, 100),
                    ),
                ),
            )
            val flow = world.engine.submit(
                world.sendTapInActivity(inboxComponent, actionId = "a-inbox-with-overlay-$overlayType")
                    .copy(expectedEffect = EffectDigests.compute(DEFAULT_RECIPIENT, DEFAULT_BODY)),
            )
            assertEquals(TaskState.HANDOFF, flow.state, "$overlayType must fail closed")
            assertEquals("observation_contains_own_ui", flow.action.reason)
            assertEquals(0, world.inputBackend.requests.size)
        }
    }

    /**
     * ③ inbox 前台、无其它自有窗口 → 允许. The single legitimate co-hosted target case: the request
     * proceeds to the approval path (nothing is dispatched before the owner authenticates).
     */
    @Test
    fun inboxForegroundAloneIsAllowed() {
        val world = ScenarioWorld("inbox-alone").apply {
            useConfig(ownPackage = TARGET_PKG, targetActivity = inboxComponent)
        }
        world.current = world.inboxObservation(
            foregroundPkg = TARGET_PKG,
            foregroundActivity = inboxComponent,
            foregroundWindowId = 10,
        )
        world.onAuth = { AuthResult.SUCCESS }
        world.onDispatch = {
            world.markSent()
            ActionResult(ActionStatus.COMPLETED, "fake_input")
        }
        val flow = world.engine.submit(
            world.sendTapInActivity(inboxComponent, actionId = "a-inbox-alone")
                .copy(expectedEffect = EffectDigests.compute(DEFAULT_RECIPIENT, DEFAULT_BODY)),
        )
        assertEquals(TaskState.COMPLETED, flow.state)
        assertEquals(ActionStatus.COMPLETED, flow.action.status)
        assertEquals(Stage.APPROVAL_REQUESTED, world.stages()[1], "approval is requested before dispatch")
        assertEquals(1, world.inputBackend.requests.size, "the owner approved one dispatch")
    }

    /** The observation own-UI rule keeps working with the co-hosted whitelist configured. */
    @Test
    fun observationWithOwnUiIsRejected() {
        val ownElement = Element(
            ref = "allow",
            role = ElementRole.BUTTON,
            label = "允许",
            value = null,
            pkg = TARGET_PKG,
            windowId = 20,
            bounds = Bounds(0, 0, 100, 100),
        )
        for (shifted in listOf(false, true)) {
            val world = ScenarioWorld("own-ui-observation-shifted=$shifted").apply {
                useConfig(ownPackage = TARGET_PKG, targetActivity = inboxComponent)
            }
            // The element belongs to a second own window, so it is not covered by the whitelist.
            world.current = world.inboxObservation(
                foregroundPkg = TARGET_PKG,
                foregroundActivity = inboxComponent,
                foregroundWindowId = 10,
                extraElements = listOf(ownElement),
                extraWindows = listOf(
                    Window(TARGET_PKG, WindowType.APPLICATION, ownedByUs = true, activity = mainActivity, windowId = 20),
                ),
            )
            val request = world.sendTapInActivity(inboxComponent, actionId = "a-own-ui-$shifted")
                .copy(expectedEffect = EffectDigests.compute(DEFAULT_RECIPIENT, DEFAULT_BODY))
            val flow = world.engine.submit(request)
            assertEquals(TaskState.HANDOFF, flow.state, "an observation carrying our own UI must be handed off")
            assertEquals("observation_contains_own_ui", flow.action.reason)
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

