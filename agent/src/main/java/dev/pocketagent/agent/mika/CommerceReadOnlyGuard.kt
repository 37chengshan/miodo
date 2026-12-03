package dev.pocketagent.agent.mika

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.ElementRole
import dev.pocketagent.engine.RiskCategory
import dev.pocketagent.engine.RiskLabels

/** Stops an observed order/cart mutation before a read-only run can request approval for it. */
internal object CommerceReadOnlyGuard {
    const val CODE = "read_only_commerce_refused"
    private val PACKAGES = setOf("com.jingdong.app.mall", "com.xunmeng.pinduoduo", "com.MobileTicket")
    private val READ_ONLY = Regex(
        """(?:只|仅)(?:查看|查询|查|比价)|(?:不要|别|不许|禁止)(?:再|去)?(?:加入?购物车|下单|购买|买票|订票|支付)|\b(?:read[- ]only|do not (?:buy|book|order|pay|add to cart))\b""", // i18n-allow: matching owner instructions
        RegexOption.IGNORE_CASE,
    )
    private val CART_OR_ORDER_WRITE = Regex(
        """^(?:加入?购物车|加到购物车|确认收货|取消订单|申请退款|确认出票|add to (?:the )?cart|confirm receipt|cancel order)""", // i18n-allow: matching control labels
    )
    private val WRITE_IDS = setOf("add_to_cart", "add_cart", "btn_buy_now", "purchase_button", "order_submit", "book_ticket")

    fun requested(goal: String): Boolean = READ_ONLY.containsMatchIn(goal)

    fun applies(request: ActionRequest): Boolean =
        request.target.pkg in PACKAGES && when (request.params) {
            ActionParams.Tap, ActionParams.LongPress, ActionParams.DoubleTap,
            is ActionParams.TapAt, is ActionParams.SetTextAt, is ActionParams.Swipe -> true
            else -> false
        }

    fun blocks(request: ActionRequest, elements: List<Element>): Boolean {
        val target = request.target
        val inWindow = elements.filter {
            it.visible && it.displayId == target.displayId && it.pkg == target.pkg &&
                (target.windowId <= 0 || it.windowId == target.windowId)
        }
        val point = when (val params = request.params) {
            is ActionParams.TapAt -> params.x to params.y
            is ActionParams.SetTextAt -> params.x to params.y
            is ActionParams.Swipe -> params.fromX to params.fromY
            else -> null
        }
        if (point != null) {
            val (x, y) = point
            return inWindow.any { x in it.bounds.left until it.bounds.right &&
                y in it.bounds.top until it.bounds.bottom && writes(it) }
        }
        val node = inWindow.firstOrNull { it.ref == target.ref } ?: return false
        return writes(node) || inWindow.any { other ->
            other !== node && writes(other) &&
                other.bounds.left >= node.bounds.left && other.bounds.right <= node.bounds.right &&
                other.bounds.top >= node.bounds.top && other.bounds.bottom <= node.bounds.bottom
        }
    }

    private fun writes(element: Element): Boolean {
        if (element.role == ElementRole.EDIT_TEXT) return false
        if (element.ref.substringAfter(":id/", "").lowercase() in WRITE_IDS) return true
        return sequenceOf(element.label, element.hint, element.stateDescription).filterNotNull().any { label ->
            RiskLabels.categoryOf(label) == RiskCategory.PAYMENT ||
                CART_OR_ORDER_WRITE.containsMatchIn(RiskLabels.normalizeLabel(label))
        }
    }
}
