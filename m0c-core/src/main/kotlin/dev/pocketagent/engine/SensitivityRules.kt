package dev.pocketagent.engine

import dev.pocketagent.contracts.ActionParams
import dev.pocketagent.contracts.ActionRequest
import dev.pocketagent.contracts.Element
import dev.pocketagent.contracts.Observation

/** Why an action needs owner approval. */
enum class SensitivityReason {
    /** Target label matches PLAN §5.5's submit/destructive word list. */
    TERM,

    /** An editor action (IME enter / send) on an input is a submit. */
    IME_SUBMIT,

    /** The observation backend flagged the target element as sensitive. */
    FLAGGED_ELEMENT,

    NONE,
}

/**
 * PLAN §5.5 sensitivity rule set. Deliberately conservative: a label match needs
 * approval regardless of the element's role, and every editor action on an input
 * is treated as a submit. `SetText` and `Scroll` never need approval by
 * themselves.
 */
object SensitivityRules {
    /** Submit / money / destructive words from PLAN §5.5. */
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

    /**
     * Normalizes whitespace and punctuation so "立 即 购 买" and "立即购买，"
     * still match. CJK characters are letters, so a letters/digits filter keeps
     * all meaningful text.
     */
    fun normalize(text: String): String =
        text.filter { it.isLetterOrDigit() }.lowercase()

    fun matchesTerm(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        val normalized = normalize(text)
        return terms.any { normalized.contains(it) }
    }

    /** Returns the first matching rule term, or null. */
    fun matchingTerm(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val normalized = normalize(text)
        return terms.firstOrNull { normalized.contains(it) }
    }

    /** Resolves the target element in [observation] when the backend still shows it. */
    fun targetElement(request: ActionRequest, observation: Observation?): Element? =
        observation?.elements?.firstOrNull {
            it.ref == request.target.ref && it.pkg == request.target.pkg
        }

    fun classify(request: ActionRequest, observation: Observation? = null): SensitivityReason {
        if (request.params is ActionParams.EditorAction) return SensitivityReason.IME_SUBMIT
        val element = targetElement(request, observation)
        if (element?.sensitive == true) return SensitivityReason.FLAGGED_ELEMENT
        if (matchesTerm(request.target.label)) return SensitivityReason.TERM
        if (matchesTerm(element?.label)) return SensitivityReason.TERM
        return SensitivityReason.NONE
    }

    fun requiresApproval(request: ActionRequest, observation: Observation? = null): Boolean =
        classify(request, observation) != SensitivityReason.NONE
}
