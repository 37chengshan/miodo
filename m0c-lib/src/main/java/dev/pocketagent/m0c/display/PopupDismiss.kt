/*
 * Ported from Poki — https://github.com/poki/poki, commit 1d27f306
 *   Original: native/ios/PokiCore/Sources/PokiCore/Repair.swift (constants) and
 *             native/ios/PokiCore/Sources/PokiCore/Routines.swift:1200-1280 (the close loop)
 *   AGPL-3.0. Logic only; rewritten in Kotlin for Android's tree.
 *
 * Changes from upstream:
 *  - the constants and the decision are separated from the tap. Upstream taps inline after a permission check;
 *    here the decision produces a candidate and the caller taps it through the same gate every other action uses.
 *  - the control vocabulary is Android's: the same words appear on buttons ("跳过", "以后再说"), and the same
 *    rule applies — only a tappable control whose text is *only* that word, alone on the screen.
 */
package dev.pocketagent.m0c.display

/**
 * Closing the ad / upgrade / permission sheet that stands between a task and its screen.
 *
 * Every rule here is a limit, and all of them come from one measured fact: an automatic tap that lands on the
 * wrong control is not recoverable, because nobody chose it. So:
 *
 *  - only a **small, explicit** vocabulary is ever tapped ("跳过", "关闭", "以后再说", "取消" and their English
 *    forms) — never a heuristic over "looks dismissive";
 *  - the control must be **the only** one on screen with that text: two "取消" buttons is a dialog where the
 *    correct answer is not obvious, and a coin flip is worse than stopping;
 *  - the screen must have **held still** for [STILL_MILLIS]: a page still animating has controls that are about
 *    to move, and tapping a moving target is how the wrong thing gets pressed;
 *  - at most [MAX_PER_STEP] per step and [MAX_PER_RUN] per run: a screen that keeps producing popups is a loop,
 *    and five is enough to notice it is a loop;
 *  - a **sensitive** word on the control means it is not a popup — "取消订单", "关闭账户" — and closing it would
 *    be the very action the owner's approval exists for.
 */
object PopupDismiss {

    /**
     * The entire vocabulary. Anything not on this list is never tapped by this component.
     *
     * Kept as words rather than a regex: a pattern like ".*关闭.*" matches 关闭账户, which is an action a person
     * must take, not a popup to clear.
     */
    val DISMISS_WORDS: Set<String> = setOf(
        "跳过", "跳過", "跳过广告", "跳过本广告", "跳过登录",
        "关闭", "關閉", "关闭广告", "关闭弹窗", "关闭窗口",
        "以后再说", "以後再說", "稍后再说", "稍後再說", "暂不", "暫不", "以后", "稍后",
        "下次再说", "下次吧", "改日再说", "残忍拒绝", "狠心拒绝", "暂不需要", "暫不需要", "不需要",
        "取消", "我知道了", "知道了", "不再提示", "不再提醒", "以后不再提示",
        // The × on an upgrade or ad sheet is a drawn glyph with no text; what it has is one of these as its
        // accessibility name. TOOLS-1124 §2.4 (coordinator 11-24) — before this the only exit on such a sheet was
        // invisible to the component.
        "×", "✕", "✖", "x", "⨯",
        "skip", "skip ad", "close", "close dialog", "not now", "later", "maybe later", "cancel", "no thanks",
        "dismiss", "remind me later", "next time",
    )

    /**
     * Words that make a control an *action*, never a dismissal — whatever dismiss word it also contains.
     *
     * The coordinator's rule for the sheets this phone actually shows (11-24): an upgrade or ad sheet's primary
     * button is exactly the control that must never be pressed by this component. [SENSITIVE_WORDS] is generic and
     * catches "取消订单"; this list is the specific pair of buttons that sit next to a 跳过 and must not be confused
     * with it — 「立即升级」「立即安装」「同意」「允许」「支付」.
     *
     * Kept separate from [SENSITIVE_WORDS] because the *reason* differs: those are actions with consequences for the
     * owner's data or money, these are actions that would silently accept an offer on their behalf.
     */
    val CONSENT_WORDS: Set<String> = setOf(
        // Updating or installing something on the owner's phone by pressing an ad.
        "立即升级", "立即安装", "立即更新", "马上升级", "现在升级", "升级", "安装", "更新",
        // Accepting an offer, a permission prompt or a payment on their behalf. 「确定」 is deliberately absent: it is
        // the ordinary confirm button of countless dialogs that are not offers, and refusing every one of them would
        // make this component useless on the very screens it exists for.
        "同意", "允许", "接受", "去开启", "去设置", "允许打开", "始终允许",
        "立即购买", "支付", "付款", "购买", "开通", "订阅", "确认支付", "确认购买",
        "install", "update", "upgrade", "agree", "allow", "accept", "buy", "pay", "purchase", "subscribe",
    )

    /**
     * Words that make a control *not* a popup, even when it also contains a dismiss word.
     *
     * The failure this prevents is severe and plausible: "取消订单" (cancel the order) contains "取消", and
     * closing it would destroy something the owner paid for — silently, by a component whose whole purpose was
     * to be harmless.
     */
    val SENSITIVE_WORDS: Set<String> = setOf(
        "订单", "訂單", "购买", "購買", "支付", "付款", "转账", "轉賬", "账户", "帳戶", "账号", "帳號",
        "删除", "刪除", "解绑", "解綁", "注销", "註銷", "退款", "订阅", "訂閱", "续费", "續費",
        "order", "pay", "purchase", "delete", "remove", "account", "unsubscribe", "refund", "transfer",
    )

    /** A screen has to hold still this long before anything is closed (upstream: 0.7 s). */
    const val STILL_MILLIS = 700L

    /** Controls closed for one step, and in one run. */
    const val MAX_PER_STEP = 2
    const val MAX_PER_RUN = 5

    /** The minimum a control has to tell us. */
    data class Control(val label: String, val clickable: Boolean, val enabled: Boolean = true)

    /** Why nothing was closed, when nothing was. */
    sealed interface Outcome {
        /** A control to tap. */
        data class Close(val label: String) : Outcome

        /** Nothing worth closing on this screen. */
        data object Nothing : Outcome

        /** The screen is still moving. */
        data object NotStill : Outcome

        /** The per-step or per-run budget is spent. */
        data class BudgetSpent(val scope: Scope) : Outcome

        /**
         * A dismiss word was there, but next to a sensitive one.
         *
         * Reported rather than silently skipped: "we saw a way out and did not take it" is a different situation
         * from "there was nothing", and the owner's step is what should decide.
         */
        data class RefusedSensitive(val label: String, val whole: String) : Outcome
    }

    enum class Scope { STEP, RUN }

    /**
     * Decides whether to close something, given the screen as it is now.
     *
     * [stillForMillis] is how long the tree has been unchanged; the caller measures it, because only the caller
     * knows how often it reads. [closedThisStep] and [closedThisRun] are the caller's counters.
     */
    fun decide(
        controls: List<Control>,
        stillForMillis: Long,
        closedThisStep: Int,
        closedThisRun: Int,
    ): Outcome {
        if (closedThisRun >= MAX_PER_RUN) return Outcome.BudgetSpent(Scope.RUN)
        if (closedThisStep >= MAX_PER_STEP) return Outcome.BudgetSpent(Scope.STEP)
        if (stillForMillis < STILL_MILLIS) return Outcome.NotStill

        // A consent control is never a dismissal — but it must not stop one either. An ad that offers "购买会员" and
        // "跳过" has exactly one right answer, and refusing the whole sheet because the offer is on it left the run
        // stuck on the ad (measured by PopupDismissInLoopTest). So consent is a filter on candidates, not a verdict.
        val tappable = controls.filter { it.clickable && it.enabled && !mentionsConsent(it.label) }

        // Anything that *mentions* a dismiss word and also mentions a sensitive one is reported, not skipped:
        // "取消订单" is a real action the owner may need, and "there was nothing to close" would be a lie about
        // a screen that plainly offered a way out.
        //
        // This is checked before the exact-match filter below, because a label like 取消订单 never reaches it —
        // and an earlier version of this file had exactly that bug: the refusal branch was unreachable code.
        tappable.firstOrNull { isSensitive(it.label) && mentionsDismissWord(it.label) }?.let {
            return Outcome.RefusedSensitive(it.label, it.label)
        }

        // Candidates for a tap: tappable, and the whole label is a dismiss word.
        //
        // "The whole label" is stricter than upstream's `contains`, on purpose: "跳过登录" contains 跳过 but is a
        // way *past the sign-in step*, and tapping it skips something the task needed. A label that is exactly
        // the word has no such second meaning.
        val candidates = tappable.filter { normalise(it.label) in dismissKeys }
        if (candidates.isEmpty()) return Outcome.Nothing

        // One, and only one: two buttons that both say 取消 is a question whose answer we do not know.
        if (candidates.size > 1) return Outcome.Nothing

        return Outcome.Close(candidates.single().label)
    }

    /**
     * Whether a control carries a word that makes it an action rather than a popup.
     *
     * Checked on the label's content, not equality: 取消订单 is exactly the case, and it contains the word.
     */
    fun isSensitive(label: String): Boolean {
        val t = normalise(label)
        return sensitiveKeys.any { t.contains(it) }
    }

    /** Precomputed once: [decide] runs on every read of a screen that may be animating. */
    private val dismissKeys: Set<String> = DISMISS_WORDS.map(::normalise).toSet()
    private val sensitiveKeys: List<String> = SENSITIVE_WORDS.map(::normalise)
    private val consentKeys: List<String> = CONSENT_WORDS.map(::normalise)

    /** True when the label names an offer's own button anywhere. */
    private fun mentionsConsent(label: String): Boolean {
        val t = normalise(label)
        return consentKeys.any { t.contains(it) }
    }

    /** True when the label contains a dismiss word anywhere. */
    private fun mentionsDismissWord(label: String): Boolean {
        val t = normalise(label)
        return dismissKeys.any { t.contains(it) }
    }

    /** Case and spacing do not distinguish a button's words; nothing else is normalised. */
    private fun normalise(s: String) = s.filterNot { it.isWhitespace() }.lowercase()
}
