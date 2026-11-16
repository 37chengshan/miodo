package dev.pocketagent.engine

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.Bounds
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.Observation

/** Why an action needs owner approval. */
enum class SensitivityReason {
    /** Observed target label matches PLAN §5.5's submit/destructive word list. */
    TERM,

    /** An editor action (IME enter / send) on an input is a submit. */
    IME_SUBMIT,

    /** The observation backend flagged the target element as sensitive. */
    FLAGGED_ELEMENT,

    /** The target hit area intersects an observed element with sensitive semantics. */
    OVERLAP,

    /** The target could not be resolved; treat the effect as unknown/sensitive. */
    UNKNOWN,

    NONE,
}

/**
 * PLAN §5.5 sensitivity rule set, derived only from OBSERVED semantics.
 *
 * The plan's target label, role and expected effect are never trusted. A click on
 * an unlabeled parent is sensitive when any observed sensitive descendant (or any
 * sensitive element whose bounds overlap the target) exists; a coordinate tap is
 * sensitive when any element under the point carries sensitive semantics.
 */
object SensitivityRules {
    val terms: List<String> = listOf(
        "发送",
        "提交订单",
        "去结算",
        "立即购买",
        "充值",
        "提现",
        "红包",
        "打赏",
        "开通",
        "续费",
        "卸载",
        "注销",
        "恢复出厂",
        "清除数据",
        "发表",
        "评论",
        "转发",
    )

    fun normalize(text: String): String =
        text.filter { it.isLetterOrDigit() }.lowercase()

    fun matchesTerm(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        val normalized = normalize(text)
        return terms.any { normalized.contains(it) }
    }

    fun matchingTerm(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val normalized = normalize(text)
        return terms.firstOrNull { normalized.contains(it) }
    }

    fun targetElement(request: ActionRequest, observation: Observation?): Element? =
        observation?.elements?.firstOrNull {
            it.visible &&
                it.ref == request.target.ref &&
                it.pkg == request.target.pkg &&
                (request.target.windowId <= 0 || it.windowId == request.target.windowId)
        }

    fun classify(
        request: ActionRequest,
        observation: Observation? = null,
        skipObservedSemantics: Boolean = false,
        unknownAsSafe: Boolean = false,
    ): SensitivityReason {
        if (request.params is ActionParams.EditorAction) return SensitivityReason.IME_SUBMIT
        if (observation == null) {
            return when (request.params) {
                ActionParams.Tap, is ActionParams.TapAt -> SensitivityReason.UNKNOWN
                else -> SensitivityReason.NONE
            }
        }
        return when (val params = request.params) {
            ActionParams.Tap -> classifyElementTap(request, observation, skipObservedSemantics, unknownAsSafe)
            is ActionParams.TapAt -> classifyPointTap(params.x, params.y, observation, skipObservedSemantics, unknownAsSafe)
            else -> SensitivityReason.NONE
        }
    }

    private fun classifyElementTap(
        request: ActionRequest,
        observation: Observation,
        skipObservedSemantics: Boolean,
        unknownAsSafe: Boolean,
    ): SensitivityReason {
        val element = targetElement(request, observation)
            ?: return SensitivityReason.UNKNOWN
        if (element.sensitive) return SensitivityReason.FLAGGED_ELEMENT
        if (matchesTerm(element.label)) return SensitivityReason.TERM
        if (skipObservedSemantics) return SensitivityReason.NONE
        val overlapsSensitive = observation.elements.any { other ->
            other !== element &&
                other.visible &&
                other.pkg == element.pkg &&
                hasSensitiveSemantics(other) &&
                intersects(element.bounds, other.bounds)
        }
        if (overlapsSensitive) return SensitivityReason.OVERLAP
        // No readable semantics means the effect is unknown. Fail closed unless
        // the test-only mutation explicitly disables that rule.
        return if (element.label.isNullOrBlank() && !unknownAsSafe) {
            SensitivityReason.UNKNOWN
        } else {
            SensitivityReason.NONE
        }
    }

    private fun classifyPointTap(
        x: Int,
        y: Int,
        observation: Observation,
        skipObservedSemantics: Boolean,
        unknownAsSafe: Boolean,
    ): SensitivityReason {
        val hits = observation.elements.filter {
            it.visible && it.bounds.contains(x, y)
        }
        if (hits.isEmpty()) return SensitivityReason.UNKNOWN
        if (!skipObservedSemantics && hits.any { hasSensitiveSemantics(it) }) {
            return SensitivityReason.OVERLAP
        }
        val direct = hits.firstOrNull { it.sensitive || matchesTerm(it.label) }
        return when {
            direct?.sensitive == true -> SensitivityReason.FLAGGED_ELEMENT
            direct != null -> SensitivityReason.TERM
            hits.all { it.label.isNullOrBlank() } && !unknownAsSafe -> SensitivityReason.UNKNOWN
            else -> SensitivityReason.NONE
        }
    }

    fun hasSensitiveSemantics(element: Element): Boolean =
        element.sensitive || matchesTerm(element.label)

    fun intersects(a: Bounds, b: Bounds): Boolean =
        a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom

    fun Bounds.contains(x: Int, y: Int): Boolean =
        x >= left && x < right && y >= top && y < bottom

    fun requiresApproval(
        request: ActionRequest,
        observation: Observation? = null,
        skipObservedSemantics: Boolean = false,
        unknownAsSafe: Boolean = false,
    ): Boolean =
        classify(request, observation, skipObservedSemantics, unknownAsSafe) != SensitivityReason.NONE
}
