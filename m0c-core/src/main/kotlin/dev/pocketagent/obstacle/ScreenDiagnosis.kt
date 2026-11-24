package dev.pocketagent.obstacle

/*
 * Portions derived from wangzan101/Mika (Apache-2.0) — deciding that a screen needs a person.
 *
 *   Source:   https://github.com/wangzan101/Mika
 *   Commit:   6408516c6639e474fbd9953be4c4bf7f0e21b763
 *   Files:    core/src/main/kotlin/com/wangzan101/mika/core/uistate/ScreenDiagnosis.kt
 *   Licence:  Apache-2.0, Copyright Mika authors — see NOTICE.
 *
 * Two edits, both stated where they happen:
 *   - Mika folds traditional Chinese into simplified before matching (`Hant.fold`); this code base has no such
 *     table, so every Chinese term is listed in both scripts instead. That keeps a Taiwan/Hong Kong app's
 *     "請完成驗證" matching without importing a conversion table for one check.
 *   - the word lists carry the captcha/verification terms from PhoneGo's `risk.py` and `agent.py` as well
 *     (MIT, see NOTICE): its list is the one measured on real apps, and Mika's alone misses "滑动验证".
 */

/**
 * What a screen is, as far as "can the agent keep acting on it" goes.
 *
 * [NEEDS_HUMAN] is the only one that means "a person must do this": it is what turns an obstacle into a request
 * instead of a retry loop.
 */
enum class ScreenState(val wire: String) {
    NORMAL("normal"),

    /** No window, or no readable element. */
    BLANK("blank"),

    /** The screen keeps changing and has not finished loading. */
    LOADING("loading"),

    /** A page positively identified as refusing capture. */
    PROTECTED("protected"),

    /** The image is persistently unusable; black pixels alone cannot tell a secure window from a display that drew nothing. */
    CAPTURE_UNAVAILABLE("capture_unavailable"),

    /** Sign-in, a verification code, a captcha or a payment: the owner has to do it. */
    NEEDS_HUMAN("needs_human"),
}

/** Why the screen needs a person. The value is what the UI and the conversation sentence are built from. */
enum class HumanReason(val wire: String) {
    CAPTCHA("captcha"),
    PAYMENT("payment"),
    LOGIN("login"),
    VERIFICATION_CODE("verification_code"),

    /**
     * The gate refused a step and wants a person, for a reason that is not one of the four named kinds (c16 F2).
     *
     * Its own value rather than null, which is what it used to be: `reasonFor` recognised only the four, so every
     * other refusal reached the card as "no reason at all" — `WaitingForOwner.kindFor` fell through to
     * [dev.pocketagent.agent.WaitingForOwner.Kind.Blocked] and the detail line was built from the same missing
     * reason. A card that says "this step needs you" with no class of stop is a card the owner cannot act on, and
     * the measured F2 report is exactly that. The gate's wire name still travels separately, for the log and for
     * [dev.pocketagent.agent.BlockedCopy], which turns it into a sentence about the *class* of stop.
     */
    BLOCKED("blocked"),

    /**
     * A step that had to be confirmed by a person and was refused or left unanswered (c16 F2).
     *
     * Separate from [BLOCKED] because the next step differs: a confirmation can simply be asked again, while a
     * blocked screen needs the owner to change something. Also an enum rather than prose, so both languages have a
     * sentence and a new wire name cannot reach the owner as English.
     */
    CONFIRM("confirm"),
}

/**
 * [reason] is the reason suggested for a hand-over; [cause] is the evidence, for the log and the developer's eye.
 */
data class ScreenCheck(
    val state: ScreenState,
    val currentApp: String?,
    val needsHuman: Boolean,
    val reason: HumanReason? = null,
    val cause: String? = null,
)

/**
 * The facts a screen reports, as plain data.
 *
 * [blackFrames] is one entry per quiet read of whether the image was all black, oldest first; empty when frames
 * are not available (no capture permission, or a build without frames). [hasWindow] means an app window with a
 * readable root; [anyWindow] means an app window at all, readable or not; [foregroundApp] is what to name when no
 * window could be read at all.
 */
data class ScreenFacts(
    val currentApp: String?,
    val hasWindow: Boolean,
    val readableElements: Int,
    val changing: Boolean,
    val blackFrames: List<Boolean> = emptyList(),
    val texts: List<String> = emptyList(),
    val passwordField: Boolean = false,
    val anyWindow: Boolean = hasWindow,
    val foregroundApp: String? = null,
)

object ScreenDiagnosis {
    const val NO_WINDOW = "no window"
    const val UNREADABLE_WINDOW = "unreadable window"
    const val DISPLAY_CAPTURE_UNAVAILABLE = "display_capture_unavailable"
    const val DISPLAY_CAPTURE = "display_capture"

    /**
     * Words that mean "prove you are a person". Deliberately specific: "验证码" alone appears on ordinary
     * settings pages (a "get a code" button in an account screen is not a challenge), so the list names the
     * puzzle and the demand, not the noun.
     */
    private val CAPTCHA = listOf(
        // Simplified
        "人机验证", "安全验证", "滑块验证", "拖动滑块", "请完成验证", "滑动验证", "图形验证码",
        "验证身份", "行为验证", "环境异常", "操作过于频繁", "向右滑动完成", "按住滑块",
        // Traditional
        "人機驗證", "安全驗證", "滑塊驗證", "拖動滑塊", "請完成驗證", "滑動驗證", "圖形驗證碼",
        "驗證身份", "行為驗證", "環境異常", "操作過於頻繁", "按住滑塊",
        // Latin
        "captcha", "verify you are human", "not a robot", "are you a robot", "i'm not a robot",
    )

    private val PAYMENT = listOf(
        "支付密码", "确认支付", "确认付款", "立即支付", "输入密码支付", "指纹支付", "面容支付",
        "支付密碼", "確認支付", "確認付款", "立即支付", "輸入密碼支付",
        "payment password", "confirm payment", "pay now", "confirm your payment",
    )

    /** A code being *sent* is the sign-in step; "请输入验证码" (type the code) is [SMS_CODE] too. */
    private val SMS_CODE = listOf(
        "获取验证码", "发送验证码", "短信验证码", "请输入验证码", "输入验证码", "重新获取",
        "獲取驗證碼", "發送驗證碼", "簡訊驗證碼", "請輸入驗證碼", "輸入驗證碼",
        "get code", "send code", "verification code", "enter the code", "one-time code",
    )

    /** The first payment phrase on screen, or null. Used by the session to name what it saw. */
    fun paymentText(texts: List<String>): String? = hit(texts, PAYMENT)

    /** The first captcha/verification phrase on screen, or null. */
    fun challengeText(texts: List<String>): String? = hit(texts, CAPTCHA)

    private fun hit(texts: List<String>, words: List<String>): String? {
        val text = texts.joinToString("\n").lowercase()
        return words.firstOrNull { it in text }
    }

    fun classify(f: ScreenFacts): ScreenCheck {
        val text = f.texts.joinToString("\n").lowercase()
        fun hit(words: List<String>): String? = words.firstOrNull { it in text }
        fun human(reason: HumanReason, cause: String) =
            ScreenCheck(ScreenState.NEEDS_HUMAN, f.currentApp, true, reason, cause)

        // A page transition can be black for a moment: if the screen is still changing, that is loading.
        if (f.changing && f.blackFrames.any { it }) {
            return ScreenCheck(ScreenState.LOADING, f.currentApp, false, cause = "black frame while the screen keeps changing")
        }
        val humanStop = when {
            hit(CAPTCHA) != null -> HumanReason.CAPTCHA to "captcha text: ${hit(CAPTCHA)}"
            hit(PAYMENT) != null -> HumanReason.PAYMENT to "payment text: ${hit(PAYMENT)}"
            f.passwordField -> HumanReason.LOGIN to "password field"
            hit(SMS_CODE) != null -> HumanReason.VERIFICATION_CODE to "verification code text: ${hit(SMS_CODE)}"
            else -> null
        }
        // Two quiet all-black reads only prove the image is unusable. Black pixels cannot tell a secure window
        // from a display that drew nothing, and the tree may still be enough to act on — so hand over only when
        // a person is needed anyway, or when there is nothing else to go on.
        if ((f.hasWindow || f.anyWindow || f.foregroundApp != null) && f.blackFrames.size >= 2 && f.blackFrames.all { it }) {
            val needsHuman = humanStop != null || f.readableElements == 0
            return ScreenCheck(
                ScreenState.CAPTURE_UNAVAILABLE,
                f.currentApp ?: f.foregroundApp,
                needsHuman,
                // With no words to go on, a person is still needed (nothing is readable) but the reason is the
                // image itself, not a captcha: naming a puzzle that was never seen would send the owner looking
                // for something that is not there.
                if (needsHuman) humanStop?.first else null,
                "frames stay black; a secure window and a display that drew nothing cannot be told apart",
            )
        }
        // The human check comes before loading: a captcha that keeps animating is still a captcha, and waiting
        // for it to settle would burn the run's budget against a screen no automatic action can pass.
        humanStop?.let { (reason, cause) -> return human(reason, cause) }
        // Activity alone is not evidence that content is about to appear: animations, timers and video keep
        // emitting events forever.
        if (f.changing && (!f.hasWindow || f.readableElements == 0)) {
            return ScreenCheck(ScreenState.LOADING, f.currentApp, false, cause = "screen keeps changing without readable content")
        }
        if (!f.hasWindow || f.readableElements == 0) {
            val cause = when {
                f.hasWindow -> "no readable elements"
                f.anyWindow || f.foregroundApp != null -> UNREADABLE_WINDOW
                else -> NO_WINDOW
            }
            return ScreenCheck(ScreenState.BLANK, f.currentApp ?: f.foregroundApp, false, cause = cause)
        }
        return ScreenCheck(ScreenState.NORMAL, f.currentApp, false)
    }
}
