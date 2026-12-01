package dev.pocketagent.m0c

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.InputBackend
import dev.pocketagent.contracts.InputPolicy
import dev.pocketagent.contracts.InputPreparationResult
import dev.pocketagent.contracts.MAIN_DISPLAY_ID
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.ApprovalEngine
import dev.pocketagent.engine.EngineConfig
import dev.pocketagent.journal.InMemoryJournalStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * tt 11-30: JD's search box is an unlabeled clickable node. The rules call its effect unknown, the owner (or hands-off)
 * approves, and the semantic click then refused it for having no label — so it could never be tapped. The gate now
 * lets that one case through as a gesture, and only that case: a send word on or around the target keeps the refusal.
 */
class UnlabeledTapPolicyTest {

    private val pkg = "com.jingdong.app.mall"
    private val clock = FakeClock()

    private fun screen(vararg extra: Element) = Observation(
        taskId = TASK_ID,
        epoch = 1L,
        capturedAt = clock.now(),
        generation = 1L,
        contentVersion = 1L,
        incarnation = "inc",
        displayId = MAIN_DISPLAY_ID,
        windows = listOf(Window(pkg, WindowType.APPLICATION, ownedByUs = false, windowId = 10, displayId = MAIN_DISPLAY_ID)),
        elements = listOf(
            Element("box", ElementRole.BUTTON, null, pkg = pkg, windowId = 10, bounds = Bounds(100, 100, 900, 200), displayId = MAIN_DISPLAY_ID),
        ) + extra,
    )

    private fun tapBox() = ActionRequest(
        actionId = "act-box",
        toolCallId = "call-box",
        observationGeneration = 1L,
        target = ActionTarget("box", pkg, 10, WindowType.APPLICATION, ElementRole.BUTTON, null, displayId = MAIN_DISPLAY_ID),
        params = ActionParams.Tap,
        deadline = clock.now() + 60_000L,
    )

    private fun policiesFor(obs: Observation): List<InputPolicy> {
        val physical = FakeInputBackend()
        val policies = mutableListOf<InputPolicy>()
        val input = object : InputBackend by physical {
            override fun prepare(
                request: ActionRequest,
                sensitive: Boolean,
                policy: InputPolicy,
                cancelled: () -> Boolean,
            ): InputPreparationResult {
                policies += policy
                return physical.prepare(request, sensitive, policy, cancelled)
            }
        }
        val engine = ApprovalEngine(
            EngineConfig(taskId = TASK_ID, targetPackage = pkg, ownPackage = OWN_PKG, recipientRef = "none", epoch = 1L),
            FakeObservationBackend { obs },
            input,
            FakeAuthenticator { AuthResult.SUCCESS },
            clock,
            InMemoryJournalStore(),
        )
        engine.submit(tapBox())
        return policies
    }

    @Test
    fun unlabeledTargetWithNothingSensitiveMayBeTapped() {
        val policies = policiesFor(screen())
        assertEquals(1, policies.size)
        assertTrue(policies.single().unlabeledTapAllowed)
    }

    @Test
    fun unlabeledTargetOverlappingASendWordKeepsTheRefusal() {
        val send = Element("send", ElementRole.BUTTON, "发送", pkg = pkg, windowId = 10, bounds = Bounds(800, 120, 880, 180), displayId = MAIN_DISPLAY_ID)
        val policies = policiesFor(screen(send))
        assertEquals(1, policies.size)
        assertFalse(policies.single().unlabeledTapAllowed)
    }

    @Test
    fun unlabeledTapAtWithNothingSensitiveIsAllowedAndMapsToCoordinateTap() {
        val physical = FakeInputBackend()
        val policies = mutableListOf<InputPolicy>()
        val input = object : InputBackend by physical {
            override fun prepare(
                request: ActionRequest,
                sensitive: Boolean,
                policy: InputPolicy,
                cancelled: () -> Boolean,
            ): InputPreparationResult {
                policies += policy
                return physical.prepare(request, sensitive, policy, cancelled)
            }
        }
        val engine = ApprovalEngine(
            EngineConfig(taskId = TASK_ID, targetPackage = pkg, ownPackage = OWN_PKG, recipientRef = "none", epoch = 1L),
            FakeObservationBackend { screen() },
            input,
            FakeAuthenticator { AuthResult.SUCCESS },
            clock,
            InMemoryJournalStore(),
        )
        val tapAt = tapBox().copy(params = ActionParams.TapAt(500, 150))
        engine.submit(tapAt)
        assertEquals(1, policies.size)
        assertTrue(policies.single().unlabeledTapAllowed)
        assertEquals(
            dev.pocketagent.engine.TapPrimitive.COORDINATE_TAP,
            dev.pocketagent.engine.SemanticClickPolicy.primitiveFor(
                sensitive = true,
                params = ActionParams.TapAt(500, 150),
                unlabeledTapAllowed = policies.single().unlabeledTapAllowed,
            ),
        )
    }

    @Test
    fun unlabeledTapAtOverlappingSensitiveWordStillRefuses() {
        val send = Element("send", ElementRole.BUTTON, "提交订单", pkg = pkg, windowId = 10, bounds = Bounds(800, 120, 880, 180), displayId = MAIN_DISPLAY_ID)
        val physical = FakeInputBackend()
        val policies = mutableListOf<InputPolicy>()
        val input = object : InputBackend by physical {
            override fun prepare(
                request: ActionRequest,
                sensitive: Boolean,
                policy: InputPolicy,
                cancelled: () -> Boolean,
            ): InputPreparationResult {
                policies += policy
                return physical.prepare(request, sensitive, policy, cancelled)
            }
        }
        val engine = ApprovalEngine(
            EngineConfig(taskId = TASK_ID, targetPackage = pkg, ownPackage = OWN_PKG, recipientRef = "none", epoch = 1L),
            FakeObservationBackend { screen(send) },
            input,
            FakeAuthenticator { AuthResult.SUCCESS },
            clock,
            InMemoryJournalStore(),
        )
        engine.submit(tapBox().copy(params = ActionParams.TapAt(500, 150)))
        assertEquals(1, policies.size)
        assertFalse(policies.single().unlabeledTapAllowed)
        assertEquals(
            dev.pocketagent.engine.TapPrimitive.NONE,
            dev.pocketagent.engine.SemanticClickPolicy.primitiveFor(
                sensitive = true,
                params = ActionParams.TapAt(500, 150),
                unlabeledTapAllowed = policies.single().unlabeledTapAllowed,
            ),
        )
    }
}
