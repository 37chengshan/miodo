package dev.pocketagent.m0c

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.InputBackend
import dev.pocketagent.contracts.InputPolicy
import dev.pocketagent.contracts.InputPreparationResult
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.DisplayBinding
import dev.pocketagent.contracts.DisplayBindings
import dev.pocketagent.engine.SendGuard
import dev.pocketagent.engine.SendProblem
import dev.pocketagent.engine.ApprovalEngine
import dev.pocketagent.engine.EngineConfig
import dev.pocketagent.journal.InMemoryJournalStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PixelObservationGateTest {
    private val clock = FakeClock()
    private fun raw() = Observation(TASK_ID, 1, clock.now(), 1,
        windows = listOf(Window(TARGET_PKG, WindowType.APPLICATION, windowId = 10)), elements = emptyList())
    private fun pixels(raw: Observation) = raw.copy(channel = "ocr", elements = listOf(
        Element("ocr:title", ElementRole.TEXT, "Mom", pkg = TARGET_PKG, windowId = 10, bounds = Bounds(0, 0, 700, 80)),
        Element("ocr:send", ElementRole.TEXT, "Send", pkg = TARGET_PKG, windowId = 10, bounds = Bounds(700, 200, 900, 280)),
    ), ocrInput = Element("ocr:input", ElementRole.EDIT_TEXT, value = "hello", pkg = TARGET_PKG,
        windowId = 10, bounds = Bounds(0, 200, 700, 280)))

    @Test fun theRealGateSeesPixelsForTheCardAndEveryRevalidation() {
        val source = raw()
        val input = FakeInputBackend()
        val auth = FakeAuthenticator()
        val engine = ApprovalEngine(EngineConfig(taskId = TASK_ID, targetPackage = TARGET_PKG,
            ownPackage = OWN_PKG, recipientRef = "ocr:title", epoch = 1),
            FakeObservationBackend { source }, input, auth, clock, InMemoryJournalStore())
        var reads = 0
        engine.installPixelObservationEnricher { reads++; pixels(it) }
        engine.submit(ActionRequest("send", "call", 1,
            ActionTarget("ocr:send", TARGET_PKG, 10, WindowType.APPLICATION, ElementRole.TEXT, "Send"),
            params = ActionParams.TapAt(800, 240), deadline = clock.now() + 60_000))
        assertEquals(1, auth.approvals.size)
        assertEquals("Mom", auth.approvals.single().effectDigest.recipient)
        assertEquals("hello", auth.approvals.single().effectDigest.body)
        assertEquals(1, input.physicalInjections)
        assertTrue(reads >= 3, "card, post-auth and commit must all use fresh pixel evidence")
    }

    @Test fun pixelEvidenceCannotReplaceBindingOrSupplyAnotherWindowsInput() {
        val source = raw()
        val engine = ApprovalEngine(EngineConfig(taskId = TASK_ID, targetPackage = TARGET_PKG,
            ownPackage = OWN_PKG, epoch = 1), FakeObservationBackend { source }, FakeInputBackend(),
            FakeAuthenticator(), clock, InMemoryJournalStore())
        engine.installPixelObservationEnricher { pixels(it).copy(displayId = 99, generation = 99) }
        assertEquals(source.displayId, engine.observeForLoop().displayId)
        assertEquals(source.generation, engine.observeForLoop().generation)
        engine.installPixelObservationEnricher { pixels(it).let { p -> p.copy(ocrInput = p.ocrInput!!.copy(windowId = 99)) } }
        assertTrue(engine.observeForLoop().elements.isEmpty())
    }

    @Test fun onlyAnApprovedWeChatSendOnTheBoundVirtualDisplayGetsThePixelPrimitive() {
        for ((pkg, authResult) in listOf("com.tencent.mm" to AuthResult.SUCCESS,
            "com.tencent.mm" to AuthResult.CANCEL, TARGET_PKG to AuthResult.SUCCESS)) {
            val source = raw().copy(displayId = 7, incarnation = "lease-a",
                windows = listOf(Window(pkg, WindowType.APPLICATION, windowId = 10, displayId = 7)))
            val physical = FakeInputBackend()
            val policies = mutableListOf<InputPolicy>()
            val input = object : InputBackend by physical {
                override fun prepare(request: ActionRequest, sensitive: Boolean, policy: InputPolicy,
                    cancelled: () -> Boolean): InputPreparationResult {
                    policies += policy
                    return physical.prepare(request, sensitive, policy, cancelled)
                }
            }
            val guard = object : SendGuard {
                override fun isSend(request: ActionRequest, observation: Observation) = true
                override fun check(request: ActionRequest, fresh: Observation, approval: Approval?): SendProblem? = null
            }
            val engine = ApprovalEngine(EngineConfig(taskId = TASK_ID, targetPackage = pkg, ownPackage = OWN_PKG,
                recipientRef = "ocr:title", epoch = 1, sendGuard = guard,
                displayBindings = DisplayBindings { DisplayBinding(7, "lease-a", "lease-a") }),
                FakeObservationBackend { source }, input, FakeAuthenticator { authResult }, clock, InMemoryJournalStore())
            engine.installPixelObservationEnricher { raw ->
                pixels(raw).let { p -> p.copy(elements = p.elements.map { it.copy(pkg = pkg, displayId = 7) },
                    ocrInput = p.ocrInput!!.copy(pkg = pkg, displayId = 7)) }
            }
            engine.submit(ActionRequest("send", "call", 1,
                ActionTarget("ocr:send", pkg, 10, WindowType.APPLICATION, ElementRole.TEXT, "Send", displayId = 7),
                params = ActionParams.TapAt(800, 240), deadline = clock.now() + 60_000))
            if (authResult == AuthResult.SUCCESS) {
                assertEquals(1, policies.size)
                assertEquals(pkg == "com.tencent.mm", policies.single().approvedPixelSend)
            } else {
                assertTrue(policies.isEmpty())
                assertEquals(0, physical.physicalInjections)
            }
        }
    }

    @Test fun stalePixelFrameBlocksNonOcrShellTargetAndPostDispatchSensitiveVerification() {
        // An unnamed shell node: this is the weak tree (≤2 unlabeled nodes) in which the host's pixel
        // evidence is admitted, and the path ref the gate must still refuse once the frame is stale.
        val shell = Element("path:10:0", ElementRole.BUTTON, null, pkg = TARGET_PKG, windowId = 10,
            bounds = Bounds(0, 100, 600, 200), actionable = true)
        val sourceWithShell = raw().copy(elements = listOf(shell))
        val input = FakeInputBackend()
        val engine = ApprovalEngine(EngineConfig(taskId = TASK_ID, targetPackage = TARGET_PKG,
            ownPackage = OWN_PKG, epoch = 1), FakeObservationBackend { sourceWithShell }, input,
            FakeAuthenticator(), clock, InMemoryJournalStore())
        engine.installPixelObservationEnricher { raw ->
            raw.copy(channel = "ocr", treeProblem = "vd_frame_stale")
        }
        val shellFlow = engine.submit(ActionRequest("tap-shell", "call-shell", 1,
            ActionTarget("path:10:0", TARGET_PKG, 10, WindowType.APPLICATION, ElementRole.BUTTON, "Row"),
            params = ActionParams.Tap, deadline = clock.now() + 60_000))
        assertEquals(dev.pocketagent.contracts.ActionStatus.NOT_DISPATCHED, shellFlow.action.status)
        assertEquals("vd_frame_stale", shellFlow.action.reason)
        assertEquals(0, input.physicalInjections)

        // Post-dispatch GenericSensitiveAction verification must return UNKNOWN("vd_frame_stale") instead of
        // mistaking a wiped empty stale OCR frame for target-disappeared COMPLETED("effect_verified").
        val payButton = Element("ocr:pay", ElementRole.BUTTON, "立即支付", pkg = TARGET_PKG, windowId = 10,
            bounds = Bounds(100, 400, 800, 500), actionable = true)
        val freshPayPixels = raw().copy(channel = "ocr", elements = listOf(payButton))
        var staleAfterCommit = false
        val payInput = FakeInputBackend().apply {
            onCommit = { staleAfterCommit = true }
        }
        val payEngine = ApprovalEngine(EngineConfig(taskId = TASK_ID, targetPackage = TARGET_PKG,
            ownPackage = OWN_PKG, epoch = 1), FakeObservationBackend { raw() }, payInput,
            FakeAuthenticator { AuthResult.SUCCESS }, clock, InMemoryJournalStore())
        payEngine.installPixelObservationEnricher { raw ->
            if (!staleAfterCommit) freshPayPixels
            else raw.copy(channel = "ocr", elements = emptyList(), treeProblem = "vd_frame_stale")
        }
        val payFlow = payEngine.submit(ActionRequest("pay", "call-pay", 1,
            ActionTarget("ocr:pay", TARGET_PKG, 10, WindowType.APPLICATION, ElementRole.BUTTON, "立即支付"),
            params = ActionParams.TapAt(450, 450), deadline = clock.now() + 60_000))
        assertEquals(1, payInput.physicalInjections)
        assertEquals(dev.pocketagent.contracts.ActionStatus.UNKNOWN, payFlow.action.status)
        assertEquals("vd_frame_stale", payFlow.action.reason)
    }
}
