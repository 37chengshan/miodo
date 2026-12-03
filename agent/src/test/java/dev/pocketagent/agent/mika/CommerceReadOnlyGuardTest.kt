package dev.pocketagent.agent.mika

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.ActionTarget
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.contracts.WindowType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CommerceReadOnlyGuardTest {
    private val pkg = "com.jingdong.app.mall"
    private val window = 31
    private val container = Element("path:31:1", ElementRole.BUTTON, pkg = pkg, windowId = window,
        bounds = Bounds(0, 0, 100, 90))
    private val cartWrite = Element("$pkg:id/add_to_cart", ElementRole.TEXT, label = "加入购物车",
        pkg = pkg, windowId = window, bounds = Bounds(10, 10, 90, 80), actionable = false)
    private val orderList = Element("path:31:2", ElementRole.BUTTON, label = "我的订单", pkg = pkg, windowId = window,
        bounds = Bounds(0, 100, 100, 190))

    private fun request(ref: String, params: ActionParams): ActionRequest = ActionRequest(
        actionId = "a1", toolCallId = "c1", observationGeneration = 1,
        target = ActionTarget(ref = ref, pkg = pkg, windowId = window, windowType = WindowType.APPLICATION),
        params = params, deadline = Long.MAX_VALUE,
    )

    @Test
    fun jdTaskBlocksCartWritesIncludingAncestorAndCoordinateActions() {
        assertTrue(CommerceReadOnlyGuard.requested(
            "打开京东，搜索 Mac mini M4 和 Mac mini M6，比较它们的价格和性能。只查看，不要加购物车或下单。",
        ))
        val screen = listOf(container, cartWrite, orderList)
        val ancestor = request(container.ref, ActionParams.Tap)
        assertTrue(CommerceReadOnlyGuard.applies(ancestor))
        assertTrue(CommerceReadOnlyGuard.blocks(ancestor, screen))
        assertTrue(CommerceReadOnlyGuard.blocks(ancestor.copy(params = ActionParams.TapAt(30, 40)), screen))
        assertTrue(CommerceReadOnlyGuard.blocks(ancestor, screen.map { it.copy(label = null) }))
        assertFalse(CommerceReadOnlyGuard.blocks(request(orderList.ref, ActionParams.Tap), screen))
        assertFalse(CommerceReadOnlyGuard.blocks(ancestor.copy(params = ActionParams.TapAt(30, 140)), screen))
        assertFalse(CommerceReadOnlyGuard.blocks(ancestor, listOf(container, cartWrite.copy(windowId = 32))))
    }

    @Test
    fun purchaseRequestDoesNotEnableTheReadOnlyPolicy() {
        assertFalse(CommerceReadOnlyGuard.requested("在京东购买指定型号"))
    }
}
