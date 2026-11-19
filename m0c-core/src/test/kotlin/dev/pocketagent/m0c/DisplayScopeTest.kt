package dev.pocketagent.m0c

import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.TargetDigests
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.HitTest
import dev.pocketagent.engine.HitTestResult
import dev.pocketagent.engine.OcclusionWindow
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class DisplayScopeTest {
    private val window = OcclusionWindow(10, TARGET_PKG, 0, WindowType.APPLICATION, 0, 0, 100, 100)

    @Test
    fun sameWindowIdOnTheMainDisplayCannotAnswerAVirtualDisplayHit() {
        assertIs<HitTestResult.OffScreen>(HitTest.test(10, 10, 10, listOf(window), targetDisplayId = 4))
    }

    @Test
    fun onlyTheOccludersOnTheTargetDisplayParticipateInHitTest() {
        val overlay = window.copy(windowId = 11, pkg = OWN_PKG, layer = 9, type = WindowType.SYSTEM)
        val virtual = window.copy(displayId = 4)
        assertEquals(HitTestResult.Clear, HitTest.test(10, 10, 10, listOf(virtual, overlay), targetDisplayId = 4))
        assertIs<HitTestResult.Occluded>(
            HitTest.test(10, 10, 10, listOf(virtual, overlay.copy(displayId = 4)), targetDisplayId = 4),
        )
        assertIs<HitTestResult.Occluded>(
            HitTest.test(10, 10, 0, listOf(virtual), resolvedTargetWindowId = 10, targetDisplayId = 4),
        )
    }

    @Test
    fun targetDigestIncludesTheDisplay() {
        val element = ScenarioWorld("digest").current.elements.first()
        assertNotEquals(TargetDigests.compute(element).sha256, TargetDigests.compute(element.copy(displayId = 4)).sha256)
    }

    @Test
    fun legacyGateRefusesANonDefaultTargetBeforePreparingInput() {
        val world = ScenarioWorld("wrong-target-display")
        val request = world.sendTap().let { it.copy(target = it.target.copy(displayId = 4)) }

        assertEquals("display_not_bound", world.engine.submit(request).action.reason)
        assertTrue(world.inputBackend.prepared.isEmpty())
        assertTrue(world.authenticator.approvals.isEmpty())
    }

    @Test
    fun aWindowThatChangesDisplaysDuringApprovalCannotReceiveTheOldApproval() {
        val world = ScenarioWorld("wrong-observed-display")
        world.onAuth = {
            world.current = world.current.copy(windows = world.current.windows.map { it.copy(displayId = 4) })
            AuthResult.SUCCESS
        }

        assertEquals("observation_wrong_display", world.engine.submit(world.sendTap()).action.reason)
        assertEquals(1, world.authenticator.approvals.size)
        assertEquals(0, world.inputBackend.physicalInjections)
    }
}
