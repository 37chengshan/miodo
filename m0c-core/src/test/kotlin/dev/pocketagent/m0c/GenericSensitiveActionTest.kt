package dev.pocketagent.m0c

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionResult
import dev.pocketagent.contracts.ActionStatus
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.Approval
import dev.pocketagent.contracts.ApprovalContract
import dev.pocketagent.contracts.AuthResult
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.Observation
import dev.pocketagent.contracts.Window
import dev.pocketagent.contracts.WindowType
import dev.pocketagent.engine.SendGuard
import dev.pocketagent.engine.SendProblem
import dev.pocketagent.engine.SensitivityReason
import dev.pocketagent.engine.SensitivityRules
import dev.pocketagent.engine.TaskState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * F02: generic sensitive actions (e-commerce checkout, settings destructive actions, unlabeled icons)
 * route through [ApprovalContract.GenericSensitiveAction] instead of failing `effect_unobservable`.
 */
class GenericSensitiveActionTest {

    private val shopPkg = "com.xunmeng.pinduoduo"
    private val settingsPkg = "com.android.settings"

    private fun obs(
        pkg: String,
        elements: List<Element>,
        windowId: Int = 10,
        activity: String? = null,
        generation: Long = 1L,
        blockedApp: Boolean = false,
    ) = Observation(
        taskId = TASK_ID,
        epoch = 1L,
        capturedAt = 1_000_000L,
        generation = generation,
        contentVersion = generation,
        incarnation = "inc-default",
        windows = listOf(Window(pkg, WindowType.APPLICATION, ownedByUs = false, activity = activity, windowId = windowId)),
        elements = elements,
        blockedApp = blockedApp,
    )

    private fun tap(element: Element, actionId: String = "act-generic") = ActionRequest(
        actionId = actionId,
        toolCallId = "call-$actionId",
        observationGeneration = 1L,
        target = ActionTarget(
            ref = element.ref,
            pkg = element.pkg,
            windowId = element.windowId,
            windowType = WindowType.APPLICATION,
            role = element.role,
            label = element.label,
        ),
        params = ActionParams.Tap,
        deadline = Long.MAX_VALUE,
    )

    @Test
    fun ecommerceOrderSubmitWithoutChatContextUsesGenericContractAndCompletesOnTransition() {
        val submitBtn = Element(
            ref = "$shopPkg:id/submit_order_btn",
            role = ElementRole.BUTTON,
            label = "提交订单",
            pkg = shopPkg,
            windowId = 10,
            bounds = Bounds(600, 2100, 1040, 2240),
            actionable = true,
        )
        val world = ScenarioWorld("pdd-submit-order")
        world.current = obs(shopPkg, listOf(submitBtn), activity = "$shopPkg/.CheckoutActivity")
        world.onAuth = { AuthResult.SUCCESS }
        world.onDispatch = {
            // Transition to payment / blocked wallet page after clicking Submit Order.
            world.current = obs(
                pkg = "com.eg.android.AlipayGphone",
                elements = emptyList(),
                windowId = 11,
                generation = world.current.generation + 1,
                blockedApp = true,
            )
            ActionResult(ActionStatus.COMPLETED, "clicked")
        }

        val flow = world.engine.submit(tap(submitBtn))

        assertEquals(TaskState.COMPLETED, flow.state)
        assertEquals(ActionStatus.COMPLETED, flow.action.status)
        assertEquals("effect_verified", flow.action.reason)
        assertEquals(1, world.authenticator.approvals.size)
        val approval = world.authenticator.approvals.single()
        assertFalse(approval.isSend)
        assertTrue(approval.contract is ApprovalContract.GenericSensitiveAction)
        val contract = approval.contract as ApprovalContract.GenericSensitiveAction
        assertEquals("提交订单", contract.targetDescription)
        assertEquals(submitBtn.bounds, contract.targetBounds)
        assertEquals(1, world.inputBackend.physicalInjections)
    }

    @Test
    fun settingsClearDataCompletesWhenDialogDismissesOrButtonConsumed() {
        val clearBtn = Element(
            ref = "$settingsPkg:id/clear_data",
            role = ElementRole.BUTTON,
            label = "清除数据",
            pkg = settingsPkg,
            windowId = 20,
            bounds = Bounds(200, 1400, 880, 1520),
            actionable = true,
        )
        val world = ScenarioWorld("settings-clear-data")
        world.current = obs(settingsPkg, listOf(clearBtn), windowId = 20)
        world.onAuth = { AuthResult.SUCCESS }
        world.onDispatch = {
            world.current = obs(
                settingsPkg,
                listOf(Element("$settingsPkg:id/status", ElementRole.TEXT, label = "已清除", pkg = settingsPkg, windowId = 20, bounds = Bounds(100, 400, 600, 480))),
                windowId = 20,
                generation = world.current.generation + 1,
            )
            ActionResult(ActionStatus.COMPLETED, "clicked")
        }

        val flow = world.engine.submit(tap(clearBtn))

        assertEquals(TaskState.COMPLETED, flow.state)
        assertEquals(1, world.inputBackend.physicalInjections)
    }

    @Test
    fun unlabeledHintOrResourceIdIsCaughtWithoutBreakingAnonymousIconUnknown() {
        val withHint = Element(
            ref = "btn_1",
            role = ElementRole.IMAGE,
            label = null,
            hint = "提交订单",
            pkg = shopPkg,
            windowId = 10,
            bounds = Bounds(0, 0, 120, 120),
            actionable = true,
        )
        assertEquals(
            SensitivityReason.TERM,
            SensitivityRules.classify(tap(withHint), obs(shopPkg, listOf(withHint))),
        )

        val withResourceId = Element(
            ref = "$shopPkg:id/btn_pay",
            role = ElementRole.IMAGE,
            label = null,
            pkg = shopPkg,
            windowId = 10,
            bounds = Bounds(0, 0, 120, 120),
            actionable = true,
        )
        assertEquals(
            SensitivityReason.TERM,
            SensitivityRules.classify(tap(withResourceId), obs(shopPkg, listOf(withResourceId))),
        )

        val anonymous = Element(
            ref = "icon_only",
            role = ElementRole.IMAGE,
            label = null,
            pkg = shopPkg,
            windowId = 10,
            bounds = Bounds(0, 0, 120, 120),
            actionable = true,
        )
        val screen = obs(shopPkg, listOf(anonymous))
        assertEquals(SensitivityReason.UNKNOWN, SensitivityRules.classify(tap(anonymous), screen))
    }

    @Test
    fun boundsOrWindowHashChangeBeforeCommitRejectsWithZeroInjections() {
        val btn = Element(
            ref = "$shopPkg:id/buy_btn",
            role = ElementRole.BUTTON,
            label = "立即购买",
            pkg = shopPkg,
            windowId = 10,
            bounds = Bounds(600, 2100, 1040, 2240),
            actionable = true,
        )
        val world = ScenarioWorld("generic-bounds-moved")
        world.current = obs(shopPkg, listOf(btn), windowId = 10)
        world.onAuth = {
            // Move bounds of the exact same element while owner is approving.
            world.current = obs(
                shopPkg,
                listOf(btn.copy(bounds = Bounds(100, 2100, 540, 2240))),
                windowId = 10,
                generation = world.current.generation + 1,
            )
            AuthResult.SUCCESS
        }

        val flow = world.engine.submit(tap(btn))

        assertEquals(TaskState.HANDOFF, flow.state)
        assertEquals("target_identity_changed", flow.action.reason)
        assertEquals(0, world.inputBackend.physicalInjections)
    }

    @Test
    fun unchangedScreenAfterGenericDispatchReportsEffectUnverified() {
        val btn = Element(
            ref = "$shopPkg:id/buy_btn",
            role = ElementRole.BUTTON,
            label = "立即购买",
            pkg = shopPkg,
            windowId = 10,
            bounds = Bounds(600, 2100, 1040, 2240),
            actionable = true,
        )
        val world = ScenarioWorld("generic-no-change")
        world.current = obs(shopPkg, listOf(btn), windowId = 10)
        world.onAuth = { AuthResult.SUCCESS }
        world.onDispatch = { ActionResult(ActionStatus.COMPLETED, "clicked") }

        val flow = world.engine.submit(tap(btn))

        assertEquals(TaskState.NEEDS_OWNER, flow.state)
        assertEquals(ActionStatus.UNKNOWN, flow.action.status)
        assertEquals("effect_unverified", flow.action.reason)
    }

    @Test
    fun sendGuardRecognizingSendWithoutConversationContextStillFailsClosed() {
        val sendBtn = Element(
            ref = "$shopPkg:id/send",
            role = ElementRole.BUTTON,
            label = "发送",
            pkg = shopPkg,
            windowId = 10,
            bounds = Bounds(800, 2100, 1000, 2200),
            actionable = true,
        )
        val guard = object : SendGuard {
            override fun isSend(request: ActionRequest, observation: Observation): Boolean = true
            override fun check(request: ActionRequest, fresh: Observation, approval: Approval?): SendProblem? = null
        }
        val world = ScenarioWorld("send-missing-context").withSendGuard(guard)
        world.current = obs(shopPkg, listOf(sendBtn), windowId = 10)

        val flow = world.engine.submit(tap(sendBtn))

        assertEquals(TaskState.HANDOFF, flow.state)
        assertEquals("effect_unobservable", flow.action.reason)
        assertEquals(0, world.authenticator.approvals.size)
        assertEquals(0, world.inputBackend.physicalInjections)
    }

    @Test
    fun weakTreeWithUpToTwoUnlabeledNodesStillTriggersPixelObservationEnricher() {
        val decor = Element(
            ref = "decor_1",
            role = ElementRole.IMAGE,
            label = null,
            value = null,
            pkg = "com.tencent.mm",
            windowId = 10,
            bounds = Bounds(0, 0, 80, 80),
        )
        val world = ScenarioWorld("weak-tree-ocr")
        world.current = obs("com.tencent.mm", listOf(decor), windowId = 10)
        var enrichCalls = 0
        world.engine.installPixelObservationEnricher { raw ->
            enrichCalls++
            raw.copy(
                channel = "ocr",
                elements = listOf(
                    Element("ocr:title", ElementRole.TEXT, "妈妈", pkg = "com.tencent.mm", windowId = 10, bounds = Bounds(300, 80, 700, 150)),
                ),
            )
        }
        val observed = world.engine.observeForLoop()
        assertEquals(1, enrichCalls)
        assertEquals("ocr", observed.channel)
        assertEquals("ocr:title", observed.elements.single().ref)
    }

    @Test
    fun inPlaceHintOrStateDescriptionSwapBeforeDispatchRejectsWithZeroInjections() {
        val btn = Element(
            ref = "$shopPkg:id/action_btn",
            role = ElementRole.IMAGE,
            label = null,
            hint = "提交订单",
            stateDescription = "待确认",
            pkg = shopPkg,
            windowId = 10,
            bounds = Bounds(600, 2100, 1040, 2240),
            actionable = true,
        )
        val world = ScenarioWorld("generic-hint-swap")
        world.current = obs(shopPkg, listOf(btn), windowId = 10)
        world.onAuth = {
            world.current = obs(
                shopPkg,
                listOf(btn.copy(hint = "立即支付10000元", stateDescription = "直接扣款")),
                windowId = 10,
                generation = world.current.generation + 1,
            )
            AuthResult.SUCCESS
        }

        val flow = world.engine.submit(tap(btn))

        assertEquals(TaskState.HANDOFF, flow.state)
        assertEquals("target_identity_changed", flow.action.reason)
        assertEquals(0, world.inputBackend.physicalInjections)
    }

    @Test
    fun topOverlaySystemDialogOrOverlappingImeRejectsGenericSensitiveActionWithZeroInjections() {
        val btn = Element(
            ref = "$shopPkg:id/submit_order_btn",
            role = ElementRole.BUTTON,
            label = "提交订单",
            pkg = shopPkg,
            windowId = 10,
            bounds = Bounds(600, 2100, 1040, 2240),
            actionable = true,
        )
        val occluders = listOf(
            Window("com.android.systemui", WindowType.SYSTEM, ownedByUs = false, windowId = 20),
            Window("com.other.overlay", WindowType.ACCESSIBILITY_OVERLAY, ownedByUs = false, windowId = 21),
            Window("com.google.android.inputmethod.latin", WindowType.INPUT_METHOD, ownedByUs = false, windowId = 22, bounds = Bounds(0, 1500, 1080, 2400)),
        )
        for (occluder in occluders) {
            val world = ScenarioWorld("generic-occluded-${occluder.type}")
            val baseWindow = Window(shopPkg, WindowType.APPLICATION, ownedByUs = false, windowId = 10)
            world.current = obs(shopPkg, listOf(btn), windowId = 10)
            world.onAuth = {
                world.current = world.current.copy(
                    windows = listOf(baseWindow, occluder),
                    generation = world.current.generation + 1,
                )
                AuthResult.SUCCESS
            }

            val flow = world.engine.submit(tap(btn))

            assertEquals(TaskState.HANDOFF, flow.state, "occluder ${occluder.type} must hand off")
            assertEquals("occluded_by_window", flow.action.reason)
            assertEquals(0, world.inputBackend.physicalInjections)
        }

        // Non-overlapping IME below a top-area button does not falsely occlude the button.
        val topBtn = btn.copy(bounds = Bounds(600, 300, 1000, 420))
        val nonOverlappingWorld = ScenarioWorld("generic-ime-non-overlapping")
        val baseWindow = Window(shopPkg, WindowType.APPLICATION, ownedByUs = false, windowId = 10)
        val imeBelow = Window("com.google.android.inputmethod.latin", WindowType.INPUT_METHOD, ownedByUs = false, windowId = 22, bounds = Bounds(0, 1400, 1080, 2400))
        nonOverlappingWorld.current = obs(shopPkg, listOf(topBtn), windowId = 10).copy(windows = listOf(baseWindow, imeBelow))
        nonOverlappingWorld.onAuth = { AuthResult.SUCCESS }
        nonOverlappingWorld.onDispatch = {
            nonOverlappingWorld.current = obs(
                "com.eg.android.AlipayGphone",
                emptyList(),
                windowId = 11,
                generation = nonOverlappingWorld.current.generation + 1,
                blockedApp = true,
            )
            ActionResult(ActionStatus.COMPLETED, "clicked")
        }
        val okFlow = nonOverlappingWorld.engine.submit(tap(topBtn))
        assertEquals(TaskState.COMPLETED, okFlow.state)
        assertEquals(1, nonOverlappingWorld.inputBackend.physicalInjections)
    }

    @Test
    fun tapAtBindsActionableSmallestElementOverDecorativeOverlayAndBlocksTamper() {
        val buyBtn = Element(
            ref = "$shopPkg:id/buy_btn",
            role = ElementRole.BUTTON,
            label = "立即购买",
            pkg = shopPkg,
            windowId = 10,
            bounds = Bounds(600, 2100, 1040, 2240),
            actionable = true,
        )
        val decorative = Element(
            ref = "$shopPkg:id/badge",
            role = ElementRole.TEXT,
            label = "已阅读协议",
            pkg = shopPkg,
            windowId = 10,
            bounds = Bounds(600, 2100, 1040, 2240),
            actionable = false,
        )
        val tapAtReq = ActionRequest(
            actionId = "act-tapat",
            toolCallId = "call-tapat",
            observationGeneration = 1L,
            target = ActionTarget("", shopPkg, 10, WindowType.APPLICATION, null, null),
            params = ActionParams.TapAt(820, 2170),
            deadline = Long.MAX_VALUE,
        )
        val world = ScenarioWorld("generic-tapat-binding")
        world.current = obs(shopPkg, listOf(buyBtn, decorative), windowId = 10)
        world.onAuth = {
            world.current = obs(
                shopPkg,
                listOf(buyBtn.copy(label = "确认转账9999"), decorative),
                windowId = 10,
                generation = world.current.generation + 1,
            )
            AuthResult.SUCCESS
        }

        val flow = world.engine.submit(tapAtReq)

        assertEquals(1, world.authenticator.approvals.size)
        val contract = world.authenticator.approvals.single().contract as ApprovalContract.GenericSensitiveAction
        assertEquals("立即购买", contract.targetDescription)
        assertEquals(TaskState.HANDOFF, flow.state)
        assertEquals("target_identity_changed", flow.action.reason)
        assertEquals(0, world.inputBackend.physicalInjections)
    }

    @Test
    fun unrelatedAsyncTextChangeDuringApprovalWaitDoesNotFalseVerifyUnchangedDispatch() {
        val btn = Element(
            ref = "$shopPkg:id/buy_btn",
            role = ElementRole.BUTTON,
            label = "立即购买",
            pkg = shopPkg,
            windowId = 10,
            bounds = Bounds(600, 2100, 1040, 2240),
            actionable = true,
        )
        val ticker = Element(
            ref = "$shopPkg:id/ticker",
            role = ElementRole.TEXT,
            label = "10人正在看",
            pkg = shopPkg,
            windowId = 10,
            bounds = Bounds(100, 200, 500, 260),
            actionable = false,
        )
        val world = ScenarioWorld("generic-async-refresh")
        world.current = obs(shopPkg, listOf(btn, ticker), windowId = 10)
        world.onAuth = {
            // While owner approves, an unrelated ticker changes without touching the target.
            world.current = obs(
                shopPkg,
                listOf(btn, ticker.copy(label = "11人正在看")),
                windowId = 10,
                generation = world.current.generation + 1,
            )
            AuthResult.SUCCESS
        }
        // Dispatch does nothing (screen stays identical to pre-dispatch `before`).
        world.onDispatch = { ActionResult(ActionStatus.COMPLETED, "clicked") }

        val flow = world.engine.submit(tap(btn))

        assertEquals(TaskState.NEEDS_OWNER, flow.state)
        assertEquals("effect_unverified", flow.action.reason)
    }

    @Test
    fun genericSensitiveActionDispatchedRecoveryRemainsFailClosedAndDisappearanceVerifiesEffect() {
        val btn = Element(
            ref = "$shopPkg:id/confirm_pay",
            role = ElementRole.BUTTON,
            label = "立即购买",
            pkg = shopPkg,
            windowId = 10,
            bounds = Bounds(600, 2100, 1040, 2240),
            actionable = true,
        )
        val world = ScenarioWorld("generic-recover-fail-closed")
        world.current = obs(shopPkg, listOf(btn), windowId = 10)
        // Dispatch succeeds and the confirm button disappears on the new screen -> effect verified.
        world.onDispatch = {
            world.current = obs(
                shopPkg,
                listOf(Element("$shopPkg:id/done", ElementRole.TEXT, label = "支付结果", pkg = shopPkg, windowId = 10, bounds = Bounds(100, 200, 500, 280))),
                windowId = 10,
                generation = world.current.generation + 1,
            )
            ActionResult(ActionStatus.COMPLETED, "clicked")
        }
        val flow = world.engine.submit(tap(btn))
        assertEquals(TaskState.COMPLETED, flow.state)

        // Simulate a mid-dispatch crash on a GenericSensitiveAction record -> recover() must fail closed (NEEDS_OWNER).
        val crashWorld = ScenarioWorld("generic-crash-journal")
        crashWorld.current = obs(shopPkg, listOf(btn), windowId = 10)
        crashWorld.onDispatch = { throw RuntimeException("simulated crash mid-dispatch") }
        try {
            crashWorld.engine.submit(tap(btn))
        } catch (_: RuntimeException) {
        }
        val recovered = crashWorld.engine.recover()
        assertEquals(TaskState.NEEDS_OWNER, recovered.state)
        assertEquals("reconcile_unverified", recovered.record.unreported.single().reason)
    }

    @Test
    fun unrelatedTextChangeBetweenDispatchApprovedAndVerifySensitiveDoesNotFalseVerifyNoOp() {
        val btn = Element(
            ref = "$shopPkg:id/buy_btn",
            role = ElementRole.BUTTON,
            label = "立即购买",
            pkg = shopPkg,
            windowId = 10,
            bounds = Bounds(600, 2100, 1040, 2240),
            actionable = true,
        )
        val ticker = Element(
            ref = "$shopPkg:id/ticker",
            role = ElementRole.TEXT,
            label = "10人正在看",
            pkg = shopPkg,
            windowId = 10,
            bounds = Bounds(100, 200, 500, 260),
            actionable = false,
        )
        val world = ScenarioWorld("generic-n3-revalidation-before")
        world.current = obs(shopPkg, listOf(btn, ticker), windowId = 10)
        world.onAuth = { AuthResult.SUCCESS }
        // Unrelated text updates AFTER dispatchApproved's initial observe() and BEFORE DispatchGate's revalidate().
        world.onBeforeEnqueue = {
            world.current = obs(
                shopPkg,
                listOf(btn, ticker.copy(label = "9人正在看")),
                windowId = 10,
                generation = world.current.generation + 1,
            )
        }
        // Physical tap produces no screen change relative to the revalidated observation.
        world.onDispatch = { ActionResult(ActionStatus.COMPLETED, "clicked") }

        val flow = world.engine.submit(tap(btn))

        assertEquals(TaskState.NEEDS_OWNER, flow.state)
        assertEquals("effect_unverified", flow.action.reason)
        assertEquals(1, world.inputBackend.physicalInjections)
    }
}
