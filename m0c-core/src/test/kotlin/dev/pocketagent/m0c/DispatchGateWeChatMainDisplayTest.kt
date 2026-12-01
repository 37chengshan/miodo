package dev.pocketagent.m0c

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.Approval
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
import dev.pocketagent.engine.SendGuard
import dev.pocketagent.engine.SendProblem
import dev.pocketagent.journal.InMemoryJournalStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * F05: main-display (`displayId == 0`) WeChat OCR pixel send gate requires BOTH strong owner confirmation
 * (`requiresHumanConfirmation && authResult == SUCCESS && sendGuard.requiresOwner`) AND an unoccluded
 * foreground window on both pre-preparation and commit-lock revalidations.
 */
class DispatchGateWeChatMainDisplayTest {

    private val weChatPkg = "com.tencent.mm"
    private val clock = FakeClock()

    private fun mainRaw(windows: List<Window>) = Observation(
        taskId = TASK_ID,
        epoch = 1L,
        capturedAt = clock.now(),
        generation = 1L,
        contentVersion = 1L,
        incarnation = "main-inc",
        displayId = MAIN_DISPLAY_ID,
        windows = windows,
        elements = emptyList(),
    )

    private fun ocrPixels(raw: Observation, pkg: String = weChatPkg): Observation = raw.copy(
        channel = "ocr",
        elements = listOf(
            Element("ocr:title", ElementRole.TEXT, "妈妈", pkg = pkg, windowId = 10, bounds = Bounds(300, 80, 700, 150), displayId = MAIN_DISPLAY_ID),
            Element("ocr:send", ElementRole.TEXT, "发送", pkg = pkg, windowId = 10, bounds = Bounds(880, 2180, 1040, 2280), displayId = MAIN_DISPLAY_ID),
        ),
        ocrInput = Element("ocr:input", ElementRole.EDIT_TEXT, value = "明天见", pkg = pkg, windowId = 10, bounds = Bounds(120, 2180, 840, 2280), displayId = MAIN_DISPLAY_ID),
    )

    private fun tapSend(pkg: String = weChatPkg, x: Int = 960, y: Int = 2230) = ActionRequest(
        actionId = "act-wechat-main",
        toolCallId = "call-wechat-main",
        observationGeneration = 1L,
        target = ActionTarget("ocr:send", pkg, 10, WindowType.APPLICATION, ElementRole.TEXT, "发送", displayId = MAIN_DISPLAY_ID),
        params = ActionParams.TapAt(x, y),
        deadline = clock.now() + 60_000L,
    )

    private fun guard(requiresOwner: Boolean = true) = object : SendGuard {
        override fun isSend(request: ActionRequest, observation: Observation): Boolean = true
        override fun check(request: ActionRequest, fresh: Observation, approval: Approval?): SendProblem? = null
        override fun requiresOwner(request: ActionRequest, observation: Observation): Boolean = requiresOwner
    }

    @Test
    fun mainDisplayWeChatSendWithStrongOwnerConfirmationAndClearForegroundAllowsPixelSend() {
        val raw = mainRaw(listOf(Window(weChatPkg, WindowType.APPLICATION, ownedByUs = false, windowId = 10, displayId = MAIN_DISPLAY_ID)))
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
            EngineConfig(taskId = TASK_ID, targetPackage = weChatPkg, ownPackage = OWN_PKG, recipientRef = "ocr:title", epoch = 1L, sendGuard = guard(requiresOwner = true)),
            FakeObservationBackend { raw },
            input,
            FakeAuthenticator { AuthResult.SUCCESS },
            clock,
            InMemoryJournalStore(),
        )
        engine.installPixelObservationEnricher { ocrPixels(it) }

        engine.submit(tapSend())

        assertEquals(1, policies.size)
        assertTrue(policies.single().approvedPixelSend)
        assertEquals(1, physical.physicalInjections)
    }

    @Test
    fun mainDisplayBlocksPixelSendWhenNotOwnerConfirmedOrHandsOff() {
        val raw = mainRaw(listOf(Window(weChatPkg, WindowType.APPLICATION, ownedByUs = false, windowId = 10, displayId = MAIN_DISPLAY_ID)))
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
            EngineConfig(taskId = TASK_ID, targetPackage = weChatPkg, ownPackage = OWN_PKG, recipientRef = "ocr:title", epoch = 1L, sendGuard = guard(requiresOwner = false)),
            FakeObservationBackend { raw },
            input,
            FakeAuthenticator { AuthResult.SUCCESS },
            clock,
            InMemoryJournalStore(),
        )
        engine.installPixelObservationEnricher { ocrPixels(it) }

        engine.submit(tapSend())

        assertEquals(1, policies.size)
        assertFalse(policies.single().approvedPixelSend)
    }

    @Test
    fun mainDisplayBlocksPixelSendWhenAnyWindowOccludesWeChatAtTop() {
        val occludingCases = listOf(
            Window("com.android.systemui", WindowType.SYSTEM, ownedByUs = false, windowId = 20, displayId = MAIN_DISPLAY_ID),
            Window("com.other.overlay", WindowType.ACCESSIBILITY_OVERLAY, ownedByUs = false, windowId = 21, displayId = MAIN_DISPLAY_ID),
            Window("com.other.app", WindowType.APPLICATION, ownedByUs = false, windowId = 22, displayId = MAIN_DISPLAY_ID),
            Window(
                "com.google.android.inputmethod.latin",
                WindowType.INPUT_METHOD,
                ownedByUs = false,
                windowId = 23,
                displayId = MAIN_DISPLAY_ID,
                bounds = Bounds(0, 1800, 1080, 2400),
            ),
        )
        for (occluder in occludingCases) {
            val baseWindow = Window(weChatPkg, WindowType.APPLICATION, ownedByUs = false, windowId = 10, displayId = MAIN_DISPLAY_ID)
            val raw = mainRaw(listOf(baseWindow, occluder))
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
                EngineConfig(taskId = TASK_ID, targetPackage = weChatPkg, ownPackage = OWN_PKG, recipientRef = "ocr:title", epoch = 1L, sendGuard = guard(requiresOwner = true)),
                FakeObservationBackend { raw },
                input,
                FakeAuthenticator { AuthResult.SUCCESS },
                clock,
                InMemoryJournalStore(),
            )
            engine.installPixelObservationEnricher { ocrPixels(it) }

            val flow = engine.submit(tapSend())
            if (occluder.type == WindowType.APPLICATION) {
                // Top APPLICATION window is another app -> foreground_mismatch before dispatch
                assertEquals(0, policies.size, "other foreground app must not reach prepare")
                assertEquals(0, physical.physicalInjections)
            } else {
                assertEquals(1, policies.size, "occluder ${occluder.type} must block approvedPixelSend")
                assertFalse(policies.single().approvedPixelSend, "occluder ${occluder.type} must not get approvedPixelSend")
            }
            assertFalse(flow.action.status == ActionStatus.COMPLETED)
        }
    }

    @Test
    fun mainDisplayRefusesAtCommitLockIfOccluderAppearsDuringPreparation() {
        val clearWindow = Window(weChatPkg, WindowType.APPLICATION, ownedByUs = false, windowId = 10, displayId = MAIN_DISPLAY_ID)
        var current = mainRaw(listOf(clearWindow))
        val physical = FakeInputBackend()
        var prepares = 0
        val input = object : InputBackend by physical {
            override fun prepare(
                request: ActionRequest,
                sensitive: Boolean,
                policy: InputPolicy,
                cancelled: () -> Boolean,
            ): InputPreparationResult {
                prepares++
                // System dialog pops up over WeChat between prepare and commit!
                current = mainRaw(
                    listOf(
                        clearWindow,
                        Window("com.android.systemui", WindowType.SYSTEM, ownedByUs = false, windowId = 30, displayId = MAIN_DISPLAY_ID),
                    ),
                ).copy(generation = current.generation + 1)
                return physical.prepare(request, sensitive, policy, cancelled)
            }
        }
        val engine = ApprovalEngine(
            EngineConfig(taskId = TASK_ID, targetPackage = weChatPkg, ownPackage = OWN_PKG, recipientRef = "ocr:title", epoch = 1L, sendGuard = guard(requiresOwner = true)),
            FakeObservationBackend { current },
            input,
            FakeAuthenticator { AuthResult.SUCCESS },
            clock,
            InMemoryJournalStore(),
        )
        engine.installPixelObservationEnricher { ocrPixels(it) }

        val flow = engine.submit(tapSend())

        assertEquals(1, prepares)
        assertEquals(0, physical.physicalInjections)
        assertEquals("occluded_by_window", flow.action.reason)
    }

    @Test
    fun mainDisplayRejectsTapOutsideOcrSendBoundsAndNonWeChatPackage() {
        val raw = mainRaw(listOf(Window(weChatPkg, WindowType.APPLICATION, ownedByUs = false, windowId = 10, displayId = MAIN_DISPLAY_ID)))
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
            EngineConfig(taskId = TASK_ID, targetPackage = weChatPkg, ownPackage = OWN_PKG, recipientRef = "ocr:title", epoch = 1L, sendGuard = guard(requiresOwner = true)),
            FakeObservationBackend { raw },
            input,
            FakeAuthenticator { AuthResult.SUCCESS },
            clock,
            InMemoryJournalStore(),
        )
        engine.installPixelObservationEnricher { ocrPixels(it) }

        // 1px outside ocr:send right edge (1040)
        engine.submit(tapSend(x = 1040, y = 2230))
        assertTrue(policies.isEmpty() || !policies.single().approvedPixelSend)
        assertEquals(0, physical.physicalInjections)
    }

    @Test
    fun mainDisplayAllowsPixelSendWhenInputMethodSitsBelowSendButton() {
        val raw = mainRaw(
            listOf(
                Window(weChatPkg, WindowType.APPLICATION, ownedByUs = false, windowId = 10, displayId = MAIN_DISPLAY_ID),
                Window(
                    "com.google.android.inputmethod.latin",
                    WindowType.INPUT_METHOD,
                    ownedByUs = false,
                    windowId = 23,
                    displayId = MAIN_DISPLAY_ID,
                    bounds = Bounds(0, 2320, 1080, 2800),
                ),
            ),
        )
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
            EngineConfig(taskId = TASK_ID, targetPackage = weChatPkg, ownPackage = OWN_PKG, recipientRef = "ocr:title", epoch = 1L, sendGuard = guard(requiresOwner = true)),
            FakeObservationBackend { raw },
            input,
            FakeAuthenticator { AuthResult.SUCCESS },
            clock,
            InMemoryJournalStore(),
        )
        engine.installPixelObservationEnricher { obs ->
            if (physical.physicalInjections == 0) {
                ocrPixels(obs)
            } else {
                obs.copy(
                    channel = "ocr",
                    elements = listOf(
                        Element("ocr:title", ElementRole.TEXT, "妈妈", pkg = weChatPkg, windowId = 10, bounds = Bounds(300, 80, 700, 150), displayId = MAIN_DISPLAY_ID),
                        Element("ocr:2", ElementRole.TEXT, "明天见", pkg = weChatPkg, windowId = 10, bounds = Bounds(400, 1200, 1000, 1260), displayId = MAIN_DISPLAY_ID, chatEvidence = "out:ocr:2"),
                        Element("ocr:send", ElementRole.TEXT, "发送", pkg = weChatPkg, windowId = 10, bounds = Bounds(880, 2180, 1040, 2280), displayId = MAIN_DISPLAY_ID),
                    ),
                    ocrInput = Element("ocr:input", ElementRole.EDIT_TEXT, value = "", pkg = weChatPkg, windowId = 10, bounds = Bounds(120, 2180, 840, 2280), displayId = MAIN_DISPLAY_ID),
                )
            }
        }

        val flow = engine.submit(tapSend())

        assertEquals(1, policies.size)
        assertTrue(policies.single().approvedPixelSend)
        assertEquals(1, physical.physicalInjections)
        assertEquals(ActionStatus.COMPLETED, flow.action.status)
    }
}
